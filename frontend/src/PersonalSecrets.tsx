import { useEffect, useState } from 'react'
import { api } from './api'
import { t } from './i18n'
import './personal-secrets.css'

export type PersonalSecret = { id: string; name: string; version: string; updatedAt: string }
export type PersonalSecretListing = { configured: boolean; items: PersonalSecret[] }

export function PersonalSecrets() {
  const [listing, setListing] = useState<PersonalSecretListing | null>(null)
  const [editor, setEditor] = useState<{ name: string; version?: string } | null>(null)
  const [renaming, setRenaming] = useState<{ secret: PersonalSecret; name: string } | null>(null)
  const [value, setValue] = useState('')
  const [revealed, setRevealed] = useState<{ name: string; value: string } | null>(null)
  const [removing, setRemoving] = useState<PersonalSecret | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')

  useEffect(() => {
    let live = true
    api<PersonalSecretListing>('/personal-secrets').then(data => {
      if (live) setListing(data)
    }).catch(e => {
      if (live) setError(e.message)
    })
    return () => { live = false }
  }, [])

  useEffect(() => {
    if (!revealed) return
    const hide = () => setRevealed(null)
    const hideOnBackground = () => { if (document.hidden) hide() }
    const timer = window.setTimeout(hide, 30000)
    document.addEventListener('visibilitychange', hideOnBackground)
    return () => {
      window.clearTimeout(timer)
      document.removeEventListener('visibilitychange', hideOnBackground)
    }
  }, [revealed])

  async function run(action: () => Promise<void>) {
    setBusy(true)
    setError('')
    setNotice('')
    try { await action() } catch (e) { setError((e as Error).message) } finally { setBusy(false) }
  }

  function edit(secret?: PersonalSecret) {
    setRevealed(null)
    setRenaming(null)
    setRemoving(null)
    setValue('')
    setEditor(secret || { name: '' })
  }

  function rename() {
    if (!renaming) return
    void run(async () => {
      const { secret, name } = renaming
      setListing(await api<PersonalSecretListing>(`/personal-secrets/${encodeURIComponent(secret.name)}/rename`, { name, version: secret.version }))
      setRenaming(null)
      setNotice(t('Название секрета сохранено'))
    })
  }

  function save() {
    if (!editor) return
    void run(async () => {
      setListing(await api<PersonalSecretListing>(`/personal-secrets/${encodeURIComponent(editor.name)}`, { value, version: editor.version }))
      setValue('')
      setEditor(null)
      setNotice(t('Секрет сохранён'))
    })
  }

  function reveal(secret: PersonalSecret) {
    setRevealed(null)
    void run(async () => {
      const result = await api<{ name: string; value: string }>(`/personal-secrets/${encodeURIComponent(secret.name)}/reveal`, {})
      if (!document.hidden) setRevealed(result)
    })
  }

  function remove() {
    if (!removing) return
    void run(async () => {
      setListing(await api<PersonalSecretListing>(`/personal-secrets/${encodeURIComponent(removing.name)}`, { version: removing.version, remove: true }))
      setRemoving(null)
      setNotice(t('Секрет удалён'))
    })
  }

  return <section className="panel server-card personal-secrets">
    <div className="panel-heading">
      <h2>{t('Личные секреты')}</h2>
      <button disabled={busy || !listing?.configured} onClick={() => edit()}>{t('Добавить секрет')}</button>
    </div>
    <div className="server-body">
      <p className="muted">{t('Токены и ключи хранятся зашифрованными вне проектов. Доступ для агентов задаётся в настройках MCP.')}</p>
      {error && <p role="alert" className="error">{t(error)}</p>}
      {notice && <p role="status">{notice}</p>}
      {!listing && !error && <p>{t('Загружаем настройки…')}</p>}
      {listing && !listing.configured && <p role="status">{t('Настройте ключ шифрования личных секретов')}</p>}
      {editor && <form className="project-form personal-secret-editor" autoComplete="off" onSubmit={e => { e.preventDefault(); save() }}>
        <label>{t('Имя переменной')}<input value={editor.name} onChange={e => setEditor({ name: e.target.value })} readOnly={!!editor.version} required pattern="[A-Z_][A-Z0-9_]{0,127}" maxLength={128} spellCheck={false}/></label>
        <label>{t('Новое значение')}<textarea value={value} onChange={e => setValue(e.target.value)} required maxLength={65536} rows={4} spellCheck={false}/></label>
        <div className="actions"><button disabled={busy}>{t('Сохранить секрет')}</button><button type="button" className="secondary" disabled={busy} onClick={() => { setEditor(null); setValue('') }}>{t('Отмена')}</button></div>
      </form>}
      {listing?.items.length === 0 && <p className="muted">{t('Личных секретов пока нет.')}</p>}
      <ul className="personal-secret-list">{listing?.items.map(secret => <li key={secret.id}>
        <div className="personal-secret-row">
          <code>{secret.name}</code>
          <div className="actions">
            <button type="button" className="secondary" disabled={busy || !listing.configured} onClick={() => revealed?.name === secret.name ? setRevealed(null) : reveal(secret)}>{t(revealed?.name === secret.name ? 'Скрыть значение' : 'Показать значение')}</button>
            <button type="button" className="secondary" disabled={busy || !listing.configured} onClick={() => edit(secret)}>{t('Заменить')}</button>
            <button type="button" className="secondary" disabled={busy || !listing.configured} onClick={() => {
              setRevealed(null); setEditor(null); setValue(''); setRemoving(null); setRenaming({ secret, name: secret.name })
            }}>{t('Изменить название')}</button>
            <button type="button" className="secondary" disabled={busy} onClick={() => { setRevealed(null); setEditor(null); setValue(''); setRenaming(null); setRemoving(secret) }}>{t('Удалить')}</button>
          </div>
        </div>
        {renaming?.secret.id === secret.id && <form className="project-form personal-secret-editor" onSubmit={e => { e.preventDefault(); rename() }}>
          <label>{t('Новое имя переменной')}<input value={renaming.name} onChange={e => setRenaming({ secret, name: e.target.value })} required pattern="[A-Z_][A-Z0-9_]{0,127}" maxLength={128} spellCheck={false}/></label>
          <div className="actions"><button disabled={busy || renaming.name === secret.name}>{t('Сохранить название')}</button><button type="button" className="secondary" disabled={busy} onClick={() => setRenaming(null)}>{t('Отмена')}</button></div>
        </form>}
        {revealed?.name === secret.name && <div className="personal-secret-reveal">
          <label>{t('Значение секрета')}<textarea value={revealed.value} readOnly spellCheck={false} rows={3}/></label>
          <button type="button" className="secondary" onClick={() => void navigator.clipboard.writeText(revealed.value).then(() => setNotice(t('Значение скопировано')), () => setError('Не удалось скопировать. Разрешите доступ к буферу обмена в браузере.'))}>{t('Скопировать значение')}</button>
        </div>}
        {removing?.id === secret.id && <div className="personal-secret-reveal" role="group" aria-label={t('Удаление секрета')}>
          <p>{t('Удалить секрет и отозвать доступ к нему у ключей MCP?')}</p>
          <div className="actions"><button disabled={busy} onClick={remove}>{t('Удалить секрет')}</button><button className="secondary" disabled={busy} onClick={() => setRemoving(null)}>{t('Отмена')}</button></div>
        </div>}
      </li>)}</ul>
    </div>
  </section>
}
