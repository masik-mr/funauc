# FunAuction (Paper 1.21.1)

Плагин аукциона в стиле FunTime (`/ah`, `/ah sell <цена>`, `/ah search <запрос>`).

## Как получить готовый .jar через GitHub Actions
1. Распакуйте этот архив.
2. Загрузите содержимое в ваш репозиторий на GitHub (включая скрытую папку `.github/workflows/build.yml`).
3. Перейдите во вкладку **Actions** → выберите **Build FunAuction JAR** → **Run workflow** (или сборка запустится сама после push).
4. Скачайте готовый `FunAuction-1.0.0.jar` из раздела **Artifacts**!

## Локальная сборка
Выполните в корне проекта:
```bash
mvn package
```
Готовый файл появится в `target/FunAuction-1.0.0.jar`.

## Установка на сервер
Положите `FunAuction-1.0.0.jar` в папку `plugins/` (для работы покупок установите **Vault** и плагин экономики, например EssentialsX).
