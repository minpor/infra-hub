import { t, useLanguage } from './i18n'
import { ImageCleanup } from './ImageCleanup'
import { Runner } from './Runner'
import { Mcp } from './Mcp'
import { PersonalSecrets } from './PersonalSecrets'
import { WebAccess } from './WebAccess'

export function Settings({ tab, owner, login }: { tab: 'runner' | 'images' | 'mcp' | 'secrets' | 'access'; owner: boolean; login: string }) {
  useLanguage()
  return <>
    <div className="page-heading"><div className="title"><p className="eyebrow">{t("УПРАВЛЕНИЕ ПЛАТФОРМОЙ")}</p><h1>{t("Настройки")}</h1></div></div>
    <nav className="settings-tabs" aria-label={t('Разделы настроек')}>
      <a href="#settings/runner" aria-current={tab === 'runner' ? 'page' : undefined}>{t('Раннер')}</a>
      {owner && <>
        <a href="#settings/images" aria-current={tab === 'images' ? 'page' : undefined}>{t('Образы')}</a>
        <a href="#settings/mcp" aria-current={tab === 'mcp' ? 'page' : undefined}>MCP</a>
        <a href="#settings/secrets" aria-current={tab === 'secrets' ? 'page' : undefined}>{t('Личные секреты')}</a>
        {login && <a href="#settings/access" aria-current={tab === 'access' ? 'page' : undefined}>{t('Доступ')}</a>}
      </>}
    </nav>
    {tab === 'images' ? <ImageCleanup/> : tab === 'mcp' ? <Mcp/> : tab === 'secrets' ? <PersonalSecrets/> : tab === 'access' ? <WebAccess ownerLogin={login}/> : <Runner embedded/>}
  </>
}
