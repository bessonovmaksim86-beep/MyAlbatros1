<#
.SYNOPSIS
    Извлекает строку product_classifier с указанным id из полного дампа
    mysqldump (backup_full.sql) и пишет готовый к исполнению INSERT в файл.

.DESCRIPTION
    Нужен, когда ссылка в базе ведёт на отсутствующий классификатор
    (например product_classifier.id = 1908), а колонку обнулить нельзя,
    потому что она NOT NULL. Такой колонкой является
    cell_receiving_batches.cell_classifier_id.

    mysqldump с --complete-insert пишет таблицу одной строкой вида:
      INSERT INTO `product_classifier` (`id`, `code`, ...) VALUES (1001,...),
      (1002,...),...;
    Скрипт разбирает эту строку на кортежи и выбирает нужный по id.

    Результат пишется в файл в UTF-8 без BOM -- его можно выполнить как есть:
      mysql -uroot -p<pass> production_system < restore_classifier_1908.sql

.PARAMETER DumpFile
    Путь к дампу, созданному с --no-create-info --complete-insert.

.PARAMETER Id
    product_classifier.id, который надо восстановить (например 1908).

.PARAMETER OutFile
    Куда записать INSERT. По умолчанию restore_classifier_<Id>.sql рядом
    с дампом.

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File docs\db-extract-classifier.ps1 `
        -DumpFile D:\backup_full.sql -Id 1908

.NOTES
    Вывод надо глазами сверить перед выполнением: если внутри значений
    встречается "),(" , разбиение на кортежи может сдвинуться.
#>
param(
    [Parameter(Mandatory = $true)][string]$DumpFile,
    [Parameter(Mandatory = $true)][long]$Id,
    [string]$OutFile
)

if (-not (Test-Path -LiteralPath $DumpFile)) {
    Write-Error "Файл не найден: $DumpFile"
    exit 1
}

if (-not $OutFile) {
    $dir = Split-Path -Parent (Resolve-Path -LiteralPath $DumpFile).ProviderPath
    $OutFile = Join-Path $dir "restore_classifier_$Id.sql"
}

$prefix = 'INSERT INTO `product_classifier` ('
$target = $null
$columns = $null

# Поток, чтобы не грузить многосотмегабайтный дамп в память целиком.
$reader = [System.IO.StreamReader]::new(
    (Resolve-Path -LiteralPath $DumpFile).ProviderPath,
    [System.Text.Encoding]::UTF8)
try {
    while ($null -ne ($line = $reader.ReadLine())) {
        if (-not $line.StartsWith($prefix)) { continue }

        $valuesStart = $line.IndexOf('VALUES ')
        if ($valuesStart -lt 0) { continue }

        $columnPart = $line.Substring($prefix.Length, $valuesStart - $prefix.Length)
        # Сначала убираем пробелы, только затем скобку: между "..." и
        # "VALUES" всегда есть пробел, TrimEnd(')') по нему не срабатывает.
        $columns = $columnPart.Trim().TrimEnd(')').Trim()
        $body = $line.Substring($valuesStart + 'VALUES '.Length).Trim().TrimEnd(';').Trim()

        # Кортежи разделаются ")," -- разбиваем по этому разделителю.
        foreach ($t in ($body -split '\)\s*,\s*\(')) {
            # Первый и последний кортежи сохраняют свою скобку, средние -- нет.
            $candidate = $t.Trim()
            if ($candidate.StartsWith('(')) { $candidate = $candidate.Substring(1) }
            if ($candidate.EndsWith(')')) { $candidate = $candidate.Substring(0, $candidate.Length - 1) }
            if ($candidate.Split(',')[0].Trim() -eq [string]$Id) {
                $target = "($candidate)"
                break
            }
        }
        break
    }
} finally {
    $reader.Dispose()
}

# UTF-8 без BOM: mysql.exe не принимает BOM в начале файла.
$encoding = New-Object System.Text.UTF8Encoding($false)

if ($null -eq $target) {
    Write-Warning "id $Id в дампе не найден -- в backup_full.sql тоже нет этой записи."
    $lines = @(
        "-- product_classifier.id = $Id в дампе НЕ найден.",
        "-- Восстанавливать нечего. Варианты:",
        "-- 1) Создать классификатор вручную (нужные code и product_name).",
        "-- 2) Перевести ссылку на существующий id:",
        "--    UPDATE cell_receiving_batches SET cell_classifier_id = <другой_id>",
        "--      WHERE cell_classifier_id = $Id;",
        "-- 3) Удалить строку приёмки, если она не нужна (потеря данных)."
    )
    [System.IO.File]::WriteAllLines($OutFile, $lines, $encoding)
    Write-Output "Записано: $OutFile"
    exit 2
}

$sql = @(
    "-- Восстановление product_classifier.id = $Id из дампа $DumpFile",
    "-- Выполнить на базе, где этого классификатора нет:",
    "--   mysql -uroot -p<pass> production_system < ""$OutFile""",
    "INSERT INTO ``product_classifier`` ($columns) VALUES",
    "$target;",
    "",
    "-- Проверка:",
    "-- SELECT id, code, product_type, product_name FROM product_classifier WHERE id = $Id;"
)
[System.IO.File]::WriteAllLines($OutFile, $sql, $encoding)

Write-Output "Записано: $OutFile"
Write-Output $target
