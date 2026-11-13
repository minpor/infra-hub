# Google Play Alpha из Infra Hub

Для приложения Aukni Android PROD релиз из `main` может одновременно обновлять APK на сайте и отправлять подписанный AAB в закрытое тестирование Google Play (`alpha`, `ru.aukni.app`). Проверка Google остаётся отдельным этапом: успешный deploy означает передачу версии, а не её одобрение.

## Подключение владельцем

1. В проекте Google Cloud `aukni-514517` включить Google Play Android Developer API и создать отдельный сервисный аккаунт без ролей Google Cloud.
2. В Play Console → Пользователи и разрешения предоставить аккаунту доступ только к Аукни: просмотр информации приложения и выпуск в тестовых каналах. Не предоставлять выпуск в production, управление пользователями или финансами.
3. Сохранить service-account JSON на сервере Infra Hub в `/opt/infra-hub/secrets/google-play/service-account.json` (каталог 0700, файл 0600). Рекомендуется сгенерировать приватный RSA-ключ на сервере и загрузить в Google только публичный X509-сертификат.
4. В `.env` стека `/opt/infra-hub/stacks/panel` указать:

   ```dotenv
   HUB_GOOGLE_PLAY_ENABLED=true
   HUB_GOOGLE_PLAY_APPLICATION_ID=b9bb8c71-0e9f-46d8-a867-d8bceb5736b1
   ```

5. Пересоздать API и deployer с `compose.live.yaml`, `compose.repositories.yaml`, `compose.deployments.yaml`. Каталог ключей монтируется только в API и deployer, не в repository worker/сборочные контейнеры.

## Следующий выпуск

Изменить Android, увеличить `versionName` в `mobile/version.properties`, выпустить dev, затем перенести проверенные изменения в `main` и запустить существующий Android PROD pipeline. `versionCode` выбирается выше опубликованного APK и версий, видимых в Google Play. Во время выпуска не редактировать приложение вручную в Play Console: Google может аннулировать API edit.

Deployer подписывает APK/AAB прежним upload-ключом, обновляет сайт, загружает AAB и ProGuard mapping в Google Play, обновляет только `alpha`, валидирует и отправляет изменения на проверку. Если уже идёт проверка, автоматизация останавливается и не отменяет её. Уведомление об этом будет в ошибке выпуска; APK к этому моменту может уже обновиться.

Результат находится в журнале deploy и артефакте `google-play.json` (канал, versionCode, SHA256, факт передачи). Повтор того же deploy использует сохранённые подписанные байты; если тот же AAB уже назначен Alpha, повторная загрузка не выполняется. При занятом другим AAB versionCode или более новом выпуске нужна новая сборка. Если незавершённый ручной выпуск Alpha мешает публикации, завершить его в Play Console.

Отключение: `HUB_GOOGLE_PLAY_ENABLED=false`, пересоздать API/deployer. APK-публикация продолжит работать. Ротация/отзыв ключа — через Google Cloud IAM; старый ключ следует удалить после проверки нового.

Проверка доступа без загрузки и отправки нового выпуска: запустить owner CLI внутри API с профилем `admin`, выключенным HTTP и scheduling, передав план:

```json
[{"action":"google-play-check","input":{"application_id":"b9bb8c71-0e9f-46d8-a867-d8bceb5736b1"}}]
```

Проверка создаёт временный API edit, читает версии и удаляет edit без commit. Она не меняет выпуски и возвращает только package, канал и максимальный versionCode.
