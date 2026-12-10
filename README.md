# Indigo Flash

Android-приложение для оптической записи Flash и EEPROM в фонарь на Indigo Linear 1.7 с загрузчиком Gekko TFB 1.1 и ATtiny44. Телефон отправляет команды вспышкой и читает ответы камерой. Обе версии работают на Android 7.0 и новее.

## Актуальные версии

| Версия | Для чего | Исходники |
| --- | --- | --- |
| [Indigo Flash Lite 3.0 (v40)](https://github.com/andreyevgenevichderbishev/IndigoFlash/releases/tag/v3.0-40) | Запись Flash и EEPROM, применение и откат `.vkp`, резервные копии, ручное подтверждение записи | Ветка `main` |
| [Indigo Flash Ext 2.10.1 (v28)](https://github.com/andreyevgenevichderbishev/IndigoFlash/releases/tag/v2.10.1-28) | Запись Flash и EEPROM, расширенные настройки камеры и подробный отчёт об оптической связи | [Ветка `ext`](https://github.com/andreyevgenevichderbishev/IndigoFlash/tree/ext) |

Обе версии используют один идентификатор приложения Android и устанавливаются по отдельности. В обоих релизах доступны подписанные APK. Файл Lite с суффиксом `-unsigned.apk` предназначен для самостоятельной подписи.

## Патч Trunite 1.0

Скачай [Trunite 1.0.vkp](patches/Trunite%201.0.vkp) для штатной Indigo 1.7. В Indigo Flash Lite открой вкладку **.vkp**, выбери файл и нажми **«Записать в фонарь»**. Для возврата исходных байтов выбери тот же файл и нажми **«Откатить»**. В обычном режиме приложение сверяет считанные байты перед записью и откатом.

Комплект Intel HEX для предыдущей версии Trunite остаётся в [папке patches](patches). Для установки Trunite 1.0 используй файл `.vkp`.

## Справка и сборка

- [Справка на русском](app/src/main/assets/manual/ru.html) и [English help](app/src/main/assets/manual/en.html).
- Настройки профилей фонаря можно менять через Gekko UI.
- Для сборки нужны JDK 17 и Android SDK 36. Команда `./gradlew :app:assembleRelease` создаёт APK без подписи. На Windows используй `.\gradlew.bat :app:assembleRelease`.
