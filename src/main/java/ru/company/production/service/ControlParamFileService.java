package ru.company.production.service;

import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.List;

/**
 * Файлы контролируемого параметра типа «Файлы» (V124).
 *
 * Технолог задаёт в операции адрес папки и количество файлов.
 * Исполнитель выбирает файлы на форме проведения, а сервис:
 *
 *   1) проверяет, что папка по адресу существует и является
 *      каталогом;
 *   2) создаёт в ней подпапку с номером изделия — при повторном
 *      контроле того же изделия рядом появляется новая папка с
 *      суффиксом «_1», «_2» и далее, прежняя не перезаписывается;
 *   3) проверяет, что файлов ровно столько, сколько требует
 *      технолог (меньше или больше — ошибка);
 *   4) кладёт файлы в подпапку под их именами.
 *
 * Работа с диском не откатывается вместе с транзакцией, поэтому
 * сервис сам убирает созданную папку, если запись оборвалась: иначе
 * после отказа проведения в папке технолога остался бы полупустой
 * каталог изделия, а следующий повтор получил бы лишний суффикс.
 */
@Service
public class ControlParamFileService {

    /**
     * Проверенная базовая папка из требования технолога.
     *
     * Пустая или несуществующая папка — ошибка с адресом в тексте:
     * исполнитель не может исправить путь, его задаёт технолог, но
     * должен понимать, почему проведение не проходит.
     */
    public Path requireBase(String folderPath) {
        if (folderPath == null || folderPath.isBlank()) {
            throw new IllegalStateException(
                    "Для параметра «Файлы» технолог не указал адрес папки"
            );
        }

        Path base;

        try {
            base = Paths.get(folderPath.trim());
        } catch (InvalidPathException ex) {
            throw new IllegalStateException(
                    "Адрес папки «" + folderPath + "» задан неверно"
            );
        }

        if (!Files.exists(base)) {
            throw new IllegalStateException(
                    "Папка «" + folderPath + "» не найдена на диске"
            );
        }

        if (!Files.isDirectory(base)) {
            throw new IllegalStateException(
                    "По адресу «" + folderPath + "» находится файл, а не папка"
            );
        }

        return base;
    }

    /**
     * Подпапка изделия, которую получит следующее проведение.
     *
     * Первая папка называется просто номером изделия, повторные —
     * «<номер>_1», «<номер>_2» и так далее: по имени видно, сколько
     * раз контролировали одно и то же изделие. Ничего не создаёт и
     * не бросает — годна и для подписи на форме.
     */
    public String targetFolderName(String folderPath, String serialNumber) {
        String baseName = safeFolderName(serialNumber);

        if (baseName == null) {
            return null;
        }

        Path base;

        try {
            base = folderPath == null || folderPath.isBlank()
                    ? null
                    : Paths.get(folderPath.trim());
        } catch (InvalidPathException ex) {
            base = null;
        }

        if (base == null || !Files.isDirectory(base)) {
            return baseName;
        }

        return nextFreeName(base, baseName);
    }

    /**
     * Создать подпапку изделия и положить в неё файлы.
     *
     * Файлы проверяются до создания папки, чтобы не оставить пустой
     * каталог при отказе. Если запись оборвалась на середине,
     * созданная папка удаляется.
     *
     * @return путь созданной папки изделия
     */
    public Path storeFiles(
            String folderPath,
            String serialNumber,
            List<MultipartFile> files,
            int expectedCount
    ) {
        if (serialNumber == null || serialNumber.isBlank()) {
            throw new IllegalStateException(
                    "У изделия ещё нет номера — папку для файлов не создать"
            );
        }

        Path base = requireBase(folderPath);

        List<MultipartFile> accepted = files == null
                ? List.of()
                : files.stream()
                        .filter(file -> file != null
                                && !file.isEmpty())
                        .toList();

        requireFileCount(accepted.size(), expectedCount);

        for (MultipartFile file : accepted) {
            if (safeFileName(file.getOriginalFilename()) == null) {
                throw new IllegalArgumentException(
                        "У выбранного файла нет имени"
                );
            }
        }

        Path folder = createInstanceFolder(base, serialNumber);

        try {
            for (MultipartFile file : accepted) {
                String name = safeFileName(file.getOriginalFilename());

                try (InputStream in = file.getInputStream()) {
                    Files.copy(
                            in,
                            folder.resolve(name),
                            StandardCopyOption.REPLACE_EXISTING
                    );
                }
            }
        } catch (IOException ex) {
            deleteQuietly(folder);

            throw new UncheckedIOException(
                    "Не удалось сохранить файлы в папку «" + folder + "»",
                    ex
            );
        }

        return folder;
    }

    /**
     * Удалить созданную папку, если проведение сорвалось после
     * записи файлов.
     */
    public void deleteQuietly(Path folder) {
        if (folder == null || !Files.exists(folder)) {
            return;
        }

        try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
            for (Path entry : entries) {
                Files.deleteIfExists(entry);
            }
        } catch (IOException ignored) {
            return;
        }

        try {
            Files.deleteIfExists(folder);
        } catch (IOException ignored) {
            // Папку убрать не вышло — исходная ошибка важнее.
        }
    }

    private static void requireFileCount(int actual, int expected) {
        if (expected <= 0) {
            throw new IllegalStateException(
                    "Технолог не указал количество файлов для этого параметра"
            );
        }

        if (actual != expected) {
            throw new IllegalStateException(
                    "Файлов должно быть ровно " + expected
                            + ", выбрано " + actual
            );
        }
    }

    /*
     * Создать папку с первым свободным именем.
     *
     * Проверка и создание — один вызов createDirectory: если папку
     * успел занять другой запрос, имя берётся следующее, а не
     * перезаписывается чужая папка.
     */
    private static Path createInstanceFolder(Path base, String serialNumber) {
        String baseName = safeFolderName(serialNumber);

        for (int suffix = 0; suffix < 1000; suffix++) {
            String name = suffix == 0
                    ? baseName
                    : baseName + "_" + suffix;

            Path candidate = base.resolve(name);

            try {
                return Files.createDirectory(candidate);
            } catch (FileAlreadyExistsException ex) {
                // Имя занято — пробуем следующее.
            } catch (IOException ex) {
                throw new UncheckedIOException(
                        "Не удалось создать папку «" + candidate + "»",
                        ex
                );
            }
        }

        throw new IllegalStateException(
                "Не удалось подобрать свободное имя папки для изделия "
                        + serialNumber
        );
    }

    private static String nextFreeName(Path base, String baseName) {
        for (int suffix = 0; suffix < 1000; suffix++) {
            String name = suffix == 0
                    ? baseName
                    : baseName + "_" + suffix;

            if (!Files.exists(base.resolve(name))) {
                return name;
            }
        }

        return baseName + "_999";
    }

    /*
     * Номер изделия как имя папки.
     *
     * Номер приходит из базы, но подставлять его в путь без
     * проверки нельзя: символы разделителей увели бы папку за
     * пределы адреса технолога.
     */
    private static String safeFolderName(String serialNumber) {
        if (serialNumber == null || serialNumber.isBlank()) {
            return null;
        }

        String cleaned = serialNumber.trim()
                .replaceAll("[\\\\/:*?\"<>|]", "_");

        return cleaned.isBlank() ? null : cleaned;
    }

    /*
     * Имя выбранного файла без пути.
     *
     * Браузер может прислать путь целиком (IE), поэтому берётся
     * только последний сегмент.
     */
    private static String safeFileName(String originalFilename) {
        if (originalFilename == null || originalFilename.isBlank()) {
            return null;
        }

        String name = originalFilename
                .replace('\\', '/')
                .trim();

        int slash = name.lastIndexOf('/');

        if (slash >= 0) {
            name = name.substring(slash + 1);
        }

        name = name.replaceAll("[\\x00-\\x1f\\x7f]", "").trim();

        return name.isBlank() ? null : name;
    }
}