import { useEffect, useState } from 'react'
import { api } from './api'
import { t, useLanguage } from './i18n'

type GitHubAccount = { githubId: string; login: string }

export function WebAccess({ ownerLogin }: { ownerLogin: string }) {
  useLanguage()
  const [accounts, setAccounts] = useState<GitHubAccount[] | null>(null)
  const [login, setLogin] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')

  useEffect(() => {
    let stopped = false
    api<GitHubAccount[]>('/web-access').then(list => {
      if (!stopped) setAccounts(list)
    }).catch(e => {
      if (!stopped) setError((e as Error).message)
    })
    return () => { stopped = true }
  }, [])

  async function changeAccess(path: string, body: object, success: string, clearLogin = false) {
    setBusy(true)
    setError('')
    setNotice('')
    try {
      setAccounts(await api<GitHubAccount[]>(path, body))
      if (clearLogin) setLogin('')
      setNotice(success)
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusy(false)
    }
  }

  return <section className="panel server-card">
    <div className="panel-heading"><h2>{t('Белый список GitHub')}</h2></div>
    <div className="server-body">
      <p>{t('Владелец')} <strong>@{ownerLogin}</strong></p>
      <p className="muted">{t('Добавленные аккаунты могут управлять проектами, серверами, сборками и деплоями. Доступами, ключами MCP и настройками секретов управляет владелец.')}</p>
      <form className="project-form" onSubmit={e => {
        e.preventDefault()
        void changeAccess('/web-access', { login }, 'Доступ выдан', true)
      }}>
        <label>{t('Логин GitHub')}<input autoComplete="off" autoCapitalize="none" disabled={busy} maxLength={40} required spellCheck={false} value={login} onChange={e => setLogin(e.target.value)}/></label>
        <button disabled={busy || !accounts || !login.trim()}>{t('Добавить аккаунт')}</button>
      </form>
      {error && <p role="alert" className="error">{t(error)}</p>}
      {notice && <p role="status">{t(notice)}</p>}
      {!accounts && !error && <p>{t('Загружаем настройки…')}</p>}
      {accounts?.length === 0 && <p className="muted">{t('В белом списке пока никого нет.')}</p>}
      <ul className="build-list" aria-label={t('Аккаунты с доступом')}>
        {accounts?.map(account => <li className="mcp-token" key={account.githubId}>
          <div>
            <div><strong>@{account.login}</strong><p className="muted">GitHub ID {account.githubId}</p></div>
            <button type="button" className="secondary" disabled={busy} onClick={() => {
              if (window.confirm(t('Отозвать доступ у @{0}?', [account.login]))) {
                void changeAccess(`/web-access/${account.githubId}/revoke`, {}, 'Доступ отозван')
              }
            }}>{t('Отозвать доступ')}</button>
          </div>
        </li>)}
      </ul>
    </div>
  </section>
}
