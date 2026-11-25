import type { Build } from './api'

export type ScenarioApplication = { kind?: string; configuration?: Record<string, string> }

export function deploymentScenario(app?: ScenarioApplication, configPath?: string | null) {
  if (configPath) return { label: 'YAML-сценарий', description: 'Сборка, деплой и проверка выполняются по YAML из репозитория.' }
  if (app?.kind === 'ANDROID') return { label: 'Android', description: 'Сборка APK и AAB → подпись на сервере → публикация файлов для скачивания.' }
  if (app?.kind === 'COMPOSE') {
    if (app.configuration?.site) return { label: 'Веб + backend', description: 'Сборка сайта и backend → публикация сайта → обновление сервиса Docker Compose → проверка.' }
    return { label: 'Docker Compose', description: 'Сборка образа → обновление сервиса Docker Compose → проверка.' }
  }
  if (app?.kind === 'STANDALONE') return { label: 'Docker-сервис', description: 'Сборка образа → запуск контейнера на сервере → проверка.' }
  return { label: 'Сценарий приложения', description: 'Сборка и выпуск по сохранённым настройкам приложения.' }
}

// Identify installed helpers from the saved command, never from project or branch names.
export function buildScenario(source: Build['source']) {
  if (!source) return 'Проверка исполнителя'
  if (source.yamlRecipe) return 'YAML-сценарий'
  if (/(?:^|[\s;&|])\/opt\/hub\/bundle-android\.py(?:\s|$)/.test(source.command)) return 'Android'
  if (/(?:^|[\s;&|])\/opt\/hub\/build-aukni-web\.py(?:\s|$)/.test(source.command)) return 'Веб + backend'
  return 'Команда репозитория'
}
