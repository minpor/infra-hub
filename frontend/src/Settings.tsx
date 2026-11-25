import { t, useLanguage } from './i18n'
import { Runner } from './Runner'
import { Mcp } from './Mcp'
import { PersonalSecrets } from './PersonalSecrets'

export function Settings({ tab }: { tab: 'runner' | 'mcp' | 'secrets' }) {
  useLanguage()
  return <>
    <div className="page-heading"><div className="title"><p className="eyebrow">{t("УПРАВЛЕНИЕ ПЛАТФОРМОЙ")}</p><h1>{t("Настройки")}</h1></div></div>
    <nav className="settings-tabs" aria-label={t("Разделы настроек")}><a href="#settings/runner" aria-current={tab === 'runner' ? 'page' : undefined}>{t("Раннер")}</a><a href="#settings/mcp" aria-current={tab === 'mcp' ? 'page' : undefined}>MCP</a><a href="#settings/secrets" aria-current={tab === 'secrets' ? 'page' : undefined}>{t('Личные секреты')}</a></nav>
    {tab === 'mcp' ? <Mcp/> : tab === 'secrets' ? <PersonalSecrets/> : <Runner embedded/>}
  </>
}
