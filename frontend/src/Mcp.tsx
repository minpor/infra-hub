import { t, useLanguage, locale } from './i18n'
import { useEffect, useRef, useState } from 'react'
import { api, type Project } from './api'

type Token = { id: string; name: string; permissions: string[]; projectIds: string[] | null; allPersonalSecrets?: boolean; secretNames?: string[]; createdAt: string; expiresAt: string | null; lastUsedAt: string | null; revokedAt: string | null }
type Settings = { url: string; tokens: Token[]; audit: { request_id: string; client: string; tool: string; created_at: string; secret_name?: string }[] }
type AccessType = 'combined' | 'releases' | 'secrets'
const permissions = [
  ['READ', 'Чтение', 'Проекты, окружения, точные SHA, статусы, логи и артефакты.'],
  ['RELEASE', 'Управление выпусками', 'Запуск, отмена сборок и деплоев, сверка прерванного выпуска и откат.'],
  ['CONFIGURE', 'Настройка', 'Включает управление выпусками. Pipeline, автоматизация и создание приложений; для всех проектов — также CPU/RAM и новые проекты.'],
]
export function Mcp() {
  useLanguage()
  const [settings, setSettings] = useState<Settings | null>(null)
  const [projects, setProjects] = useState<Project[]>([])
  const [name, setName] = useState('')
  const [rights, setRights] = useState(['READ', 'RELEASE'])
  const [allProjects, setAllProjects] = useState(true)
  const [selected, setSelected] = useState<string[]>([])
  const [accessType, setAccessType] = useState<AccessType>('combined')
  const [days, setDays] = useState(0)
  const [created, setCreated] = useState<{id: string; token: string; secretsOnly: boolean; rotated: boolean} | null>(null)
  const newKeyPanel = useRef<HTMLElement>(null)
  const [renaming, setRenaming] = useState<{id: string; name: string} | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [message, setMessage] = useState('')
  async function refresh() { const [value, list] = await Promise.all([api<Settings>('/mcp-settings'), api<Project[]>('/projects')]); setSettings(value); setProjects(list) }
  useEffect(() => { let stopped = false; Promise.all([api<Settings>('/mcp-settings'), api<Project[]>('/projects')]).then(([value, list]) => { if (!stopped) { setSettings(value); setProjects(list) } }).catch(e => { if (!stopped) setError((e as Error).message) }); return () => { stopped = true } }, [])
  useEffect(() => { if (created?.rotated) newKeyPanel.current?.focus() }, [created])
  const secretsOnly = accessType === 'secrets'
  const readSecrets = accessType !== 'releases'
  async function renameToken() {
    if (!renaming) return
    setBusy(true)
    setError('')
    setMessage('')
    try {
      await api(`/mcp-settings/tokens/${renaming.id}/rename`, { name: renaming.name })
      setRenaming(null)
      setMessage(t('Название клиента сохранено'))
      await refresh()
    } catch (e) { setError((e as Error).message) } finally { setBusy(false) }
  }
  async function rotateToken(token: Token) {
    if (!window.confirm(t('Заменить ключ для «{0}»? Старый ключ сразу перестанет работать. Обновите конфигурацию клиента после замены.', [token.name]))) return
    setBusy(true)
    setError('')
    setMessage('')
    if (created?.id === token.id) setCreated(null)
    try {
      const key = await api<{id: string; token: string}>(`/mcp-settings/tokens/${token.id}/rotate`, {})
      setCreated({ ...key, secretsOnly: token.permissions.length === 1 && token.permissions.includes('SECRET_READ'), rotated: true })
    } catch (e) { setError((e as Error).message) } finally { setBusy(false) }
  }
  async function copy(value: string, label: string) { try { await navigator.clipboard.writeText(value); setMessage(label) } catch { setError("Не удалось скопировать. Разрешите доступ к буферу обмена в браузере.") } }
  const serverName = created?.secretsOnly ? 'infra_hub_secrets' : 'infra_hub'
  const config = (token: string) => JSON.stringify({ mcpServers: { [serverName]: { url: settings?.url, headers: { Authorization: `Bearer ${token}` } } } }, null, 2)
  const hermesConfig = (token: string) => `mcp_servers:\n  ${serverName}:\n    url: ${JSON.stringify(settings?.url)}\n    headers:\n      Authorization: ${JSON.stringify('Bearer ' + token)}\n    supports_parallel_tool_calls: false\n    timeout: 120\n`
  return <>
    <section className="panel server-card"><div className="panel-heading"><h2>{t("MCP для агентов")}</h2></div><div className="server-body">
      <p>{t('Подключите MCP-клиент для работы с выпусками и личными секретами в пределах выданных прав.')}</p>
      {settings ? <><label>{t("Адрес MCP")}<input readOnly value={settings.url}/></label><button type="button" className="secondary" onClick={() => void copy(settings.url, t("Адрес MCP скопирован"))}>{t("Скопировать адрес")}</button></> : <p>{t("Загружаем настройки…")}</p>}
      <p className="note">{t("Агент передаёт точный SHA после push в GitHub. Уже запущенный автоматический выпуск переиспользуется. Результат сборки и результат деплоя выдаются отдельно. Начатое переключение завершается с проверкой фактического состояния.")}</p>
    </div></section>
    {error && <p role="alert" className="error">{t(error)}</p>}
    {message && <p role="status">{t(message)}</p>}
    {created && <section className="panel server-card" ref={newKeyPanel} tabIndex={-1} aria-labelledby="mcp-new-key-heading"><div className="panel-heading"><h2 id="mcp-new-key-heading">{t(created.rotated ? 'Ключ заменён' : 'Ключ создан')}</h2></div><div className="server-body">
      <p>{t("Скопируйте ключ или готовую конфигурацию сейчас. После закрытия или обновления страницы ключ повторно не показывается.")}</p>
      <div className="actions"><button onClick={() => void copy(created.token, t("Ключ MCP скопирован"))}>{t("Скопировать ключ")}</button><button onClick={() => void copy(config(created.token), t('Конфигурация MCP скопирована'))}>{t('Скопировать JSON')}</button><button onClick={() => void copy(hermesConfig(created.token), t("Конфигурация Hermes скопирована"))}>{t("Скопировать для Hermes")}</button></div>
      <pre className="config-preview">{config('<MCP_TOKEN>')}</pre>
      <p className="muted">{t('Для подключения укажите адрес MCP и передайте ключ в заголовке Authorization: Bearer.')}</p>
      <button className="secondary" onClick={() => setCreated(null)}>{t("Готово, скрыть ключ")}</button>
    </div></section>}
    <form className="panel project-form" onSubmit={async e => {
      e.preventDefault(); setBusy(true); setError(''); setMessage('')
      try {
        if (!secretsOnly && !allProjects && !selected.length) throw new Error(t("Выберите хотя бы один проект"))
        const key = await api<{id: string; token: string}>('/mcp-settings/tokens', {
          name: name.trim(), permissions: [...(secretsOnly ? [] : rights), ...(readSecrets ? ['SECRET_READ'] : [])],
          projectIds: secretsOnly || allProjects ? null : selected, expiresInDays: days,
        })
        setCreated({ ...key, secretsOnly, rotated: false })
        await refresh()
      } catch (e) { setError((e as Error).message) } finally { setBusy(false) }
    }}>
      <h2>{t("Новый ключ доступа")}</h2>
      <label>{t("Название клиента")}<input required maxLength={80} value={name} onChange={e => setName(e.target.value)}/></label>
      <label>{t('Тип доступа')}<select disabled={busy} value={accessType} onChange={e => setAccessType(e.target.value as AccessType)}>
        <option value="combined">{t('Выпуски и личные секреты')}</option><option value="releases">{t('Проекты и выпуски')}</option><option value="secrets">{t('Чтение личных секретов')}</option>
      </select></label>
      {readSecrets && <p className="note">{t('Ключ позволяет читать значения всех текущих и будущих личных секретов. Выдавайте его доверенному клиенту.')}</p>}
      {!secretsOnly && <>
      <fieldset className="permission-options"><legend>{t("Права")}</legend>{permissions.map(([value, title, description]) => <label key={value}><input type="checkbox" checked={rights.includes(value)} disabled={value === 'READ'} onChange={e => setRights(old => e.target.checked ? [...new Set([...old, value, ...(value === 'CONFIGURE' ? ['RELEASE'] : [])])] : old.filter(p => p !== value && !(value === 'RELEASE' && p === 'CONFIGURE')))}/><span><strong>{t(title)}</strong><small>{t(description)}</small></span></label>)}</fieldset>
      <fieldset className="permission-options"><legend>{t("Проекты")}</legend><label><input type="checkbox" checked={allProjects} onChange={e => setAllProjects(e.target.checked)}/><span>{t("Все проекты, включая будущие")}</span></label>{!allProjects && projects.map(p => <label key={p.id}><input type="checkbox" checked={selected.includes(p.id)} onChange={e => setSelected(old => e.target.checked ? [...old, p.id] : old.filter(id => id !== p.id))}/><span>{p.name}</span></label>)}</fieldset>
      </>}
      <label>{t("Срок действия")}<select value={days} onChange={e => setDays(Number(e.target.value))}><option value={0}>{t("Без срока")}</option><option value={1}>{t('1 день')}</option><option value={30}>{t("30 дней")}</option><option value={90}>{t("90 дней")}</option><option value={365}>{t("1 год")}</option></select></label>
      <p className="muted">{t("Доступ действует самостоятельно, без входа владельца в браузере. Отзыв ключа сразу прекращает новые MCP-запросы. SSH-ключи и ключ подписи Android клиенту не выдаются.")}</p>
      <button disabled={busy || !settings || !name.trim()}>{busy ? t("Создаём…") : t("Создать ключ")}</button>
    </form>
    <section className="panel server-card"><div className="panel-heading"><h2>{t("Ключи доступа")}</h2></div><div className="server-body">{settings?.tokens.length === 0 ? <p className="muted">{t('Ключей пока нет.')}</p> : settings?.tokens.map(token => {
      const expired = token.expiresAt !== null && new Date(token.expiresAt).getTime() <= Date.now()
      const state = token.revokedAt ? t("Отозван") : expired ? t("Истёк") : t("Активен")
      const projectRights = permissions.filter(([right]) => token.permissions.includes(right))
      return <article className="mcp-token" key={token.id}><div><strong>{token.name}</strong><span className="badge">{state}</span></div>
        {projectRights.length > 0 && <p className="muted">{projectRights.map(([, title]) => t(title)).join(' · ')} · {token.projectIds ? token.projectIds.map(id => projects.find(p => p.id === id)?.name || id).join(', ') : t("Все проекты")}</p>}
        {token.permissions.includes('SECRET_READ') && <p className="muted">{t('Чтение личных секретов')} · {token.allPersonalSecrets ? t('Все личные секреты, включая будущие') : token.secretNames?.join(', ') || t('Нет доступных секретов')}</p>}
        <p className="muted">{t("Последнее обращение:")} {token.lastUsedAt ? new Date(token.lastUsedAt).toLocaleString(locale()) : t("ещё не было")} · {token.expiresAt ? t("до {0}", [new Date(token.expiresAt).toLocaleDateString(locale())]) : t("без срока")}</p>
        {renaming?.id === token.id ? <form className="project-form" onSubmit={e => { e.preventDefault(); void renameToken() }}>
          <label>{t('Новое название клиента')}<input required maxLength={80} value={renaming.name} onChange={e => setRenaming({ id: token.id, name: e.target.value })}/></label>
          <div className="actions"><button disabled={busy || !renaming.name.trim()}>{t('Сохранить название')}</button><button type="button" className="secondary" disabled={busy} onClick={() => setRenaming(null)}>{t('Отмена')}</button></div>
        </form> : <div className="actions">
          <button className="secondary" disabled={busy} onClick={() => setRenaming({ id: token.id, name: token.name })}>{t('Изменить название')}</button>
          {!token.revokedAt && !expired && <>
            <button className="secondary" disabled={busy} onClick={() => void rotateToken(token)}>{t('Заменить ключ')}</button>
            <button className="secondary" disabled={busy} onClick={async () => { setBusy(true); setError(''); try { await api(`/mcp-settings/tokens/${token.id}/revoke`, {}); if (created?.id === token.id) setCreated(null); await refresh() } catch (e) { setError((e as Error).message) } finally { setBusy(false) } }}>{t("Отозвать ключ")} {token.name}</button>
          </>}
        </div>}
      </article>
    })}</div></section>
    {!!settings?.audit.length && <section className="panel server-card"><div className="panel-heading"><h2>{t('Журнал MCP')}</h2></div><div className="server-body">{settings.audit.map(row => <p key={row.request_id}><strong>{row.client}</strong> · <code>{row.tool}</code>{row.secret_name && <> · <code>{row.secret_name}</code></>} · {new Date(row.created_at).toLocaleString(locale())}</p>)}</div></section>}
  </>
}
