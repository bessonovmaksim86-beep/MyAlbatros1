# Откат тестовых данных по системам (после проверки запуска)

Документ нужен, если на машине, где проверяли запуск модели «система =
датчик + прибор», остались тестовые техпроцессы, заведённые «для
проверки» (ТП систем с 1–2 операциями). **Обязательным откат не
является:** миграции V104–V107 аддитивны и безопасно накатываются поверх
уже созданных заказов с системами и приборами — приложение запускается
без каких-либо удалений.

## Что безопасно, а что нет

| Данные | Влияние на запуск | Рекомендация |
|---|---|---|
| Миграции V104–V107 | Накатываются чисто, значения `numbering_key` не меняются | Ничего не делать |
| Заказы покупателей с системами/приборами | Безвредны, пока не поставлены в план | Оставить или удалить через UI диспетчера |
| Тестовые ТП систем (1–2 операции) | Безвредны, если ни один заказ на них не сослан | Удалить через UI технолога либо SQL ниже |

Удалять что-либо SQL следует только на копии/после резервной копии и
при остановленном приложении.

## Шаг 1. Найти тестовые ТП систем

ТП систем — это те, что привязаны к классификаторам типа `SYSTEM`
(`product_classifiers.product_type = 'SYSTEM'`).

```sql
-- ТП, назначенные классификаторам систем, и число их операций.
SELECT tp.id,
       tp.name                       AS tech_process,
       pc.code                       AS system_code,
       pc.name                       AS system_name,
       (SELECT COUNT(*)
          FROM tech_process_operations n
         WHERE n.tech_process_id = tp.id) AS operations
  FROM tech_processes tp
  JOIN tech_process_classifiers tpc ON tpc.tech_process_id = tp.id
  JOIN product_classifiers pc       ON pc.id = tpc.classifier_id
 WHERE pc.product_type = 'SYSTEM'
 ORDER BY pc.code;
```

## Шаг 2. Убедиться, что на них нет ссылок

ТП нельзя удалять, если на него уже ссылается выпуск (производственный
заказ) или позиция заказа покупателя — иначе останутся «висячие»
ссылки.

```sql
-- Заказы, ссылающиеся на проверяемые ТП. Должно быть пусто.
SELECT po.id, po.number, po.tech_process_id
  FROM production_orders po
 WHERE po.tech_process_id IN (
        SELECT tpc.tech_process_id
          FROM tech_process_classifiers tpc
          JOIN product_classifiers pc ON pc.id = tpc.classifier_id
         WHERE pc.product_type = 'SYSTEM');
```

Если строки есть — ТП уже в работе, удалять его через SQL нельзя;
снимите заказы в интерфейсе.

## Шаг 3. Отвязать ТП от классификатора и удалить

Тестовый ТП систем обычно не нужен вовсе — реальный маршрут заведёт
технолог. Достаточно отвязать его от классификатора (классификатор
системы при этом остаётся), после чего осиротевший ТП можно удалить.

```sql
-- 3.1. Отвязать тестовые ТП систем от классификаторов.
DELETE tpc
  FROM tech_process_classifiers tpc
  JOIN product_classifiers pc ON pc.id = tpc.classifier_id
 WHERE pc.product_type = 'SYSTEM';

-- 3.2. Удалить осиротевшие ТП систем (только не используемые заказами).
DELETE tp
  FROM tech_processes tp
 WHERE NOT EXISTS (
        SELECT 1 FROM tech_process_classifiers tpc
         WHERE tpc.tech_process_id = tp.id)
   AND NOT EXISTS (
        SELECT 1 FROM production_orders po
         WHERE po.tech_process_id = tp.id);
```

Удаление каскадом снимет узлы и операции ТП по внешним ключам
`ON DELETE CASCADE`.

## Про «мёртвые» резервы серийников систем

Старым порядком при создании позиции заказа с системой мог зарезервироваться
серийник `SYSTEM` (`max+1` по ряду классификатора). Он безвреден, но
номеровые ряды систем теперь задаются прибором (V107), и такие резервы
не будут использованы. Очистить (только реально свободные, без строки
выпуска и без событий журнала):

```sql
-- Освободить зарезервированные, но неиспользованные серийники систем.
DELETE ps
  FROM product_serials ps
 WHERE ps.product_type = 'SYSTEM'
   AND ps.device_serial_id IS NULL
   AND ps.issued_production_order_id IS NULL
   AND NOT EXISTS (SELECT 1 FROM production_order_items i
                    WHERE i.serial_id = ps.id)
   AND NOT EXISTS (SELECT 1 FROM serial_movement_events e
                    WHERE e.serial_id = ps.id);
```

## Откат самих миграций (не требуется)

Если возникнет потребность откатить схему V104–V107 (например, вернуть
скрипт на прежнюю ветку без наката), удаляется колонка `device_serial_id`,
`numbering_key` возвращается к прежнему определению (V27), снимаются
`instance_serial_id`, `binding_product_type`, служебные колонки
`production_item_links`. **Это крайняя мера** — штатно достаточно просто
не применять новые миграции, а приложение на прежней ветке работает со
старой схемой.
