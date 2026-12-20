import './application-secrets.css'
import { useEffect, useState } from 'react'
import { api } from './api'
import { t } from './i18n'

type Secret = { name: string; version: string; updatedAt: string }
type Listing = { configured: boolean; items: Secret[] }
export function ApplicationSecrets({ applicationId, environment, disabled, build = false }: { applicationId: string; environment: string; disabled: boolean; build?: boolean }) {
  const [listing, setListing] = useState<Listing | null>(null)
  const [name, setName] = useState('')
  const [value, setValue] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState('')
  const [removing, setRemoving] = useState<Secret | null>(null)
  const refresh = () => api<Listing>(`/applications/${applicationId}/secrets`).then(setListing)
  useEffect(() => { let live = true; api<Listing>(`/applications/${applicationId}/secrets`).then(x => { if (live) setListing(x) }).catch(() => { if (live) setError(t('Не удалось загрузить секреты')) }); return () => { live = false } }, [applicationId])
  async function save(secretName: string, remove: boolean) {
    setBusy(true); setError(''); setNotice('')
    try {
      const current = listing?.items.find(s => s.name === secretName)
      await api(`/applications/${applicationId}/secrets/${encodeURIComponent(secretName)}`, { version: current?.version || null, ...(remove ? { remove: true } : { value }) })
      setValue(''); setName(''); setRemoving(null); await refresh()
      setNotice(t('Сохранено. Изменения применятся при следующем выпуске.'))
    } catch (e) { setError((e as Error).message) } finally { setBusy(false) }
  }
  return <details className="note application-secrets"><summary>{t(build ? 'Секреты Android-сборки' : 'Секреты приложения')} · {environment.toUpperCase()}</summary>
    <p className="muted">{t(build ? 'Значения зашифрованы и доступны только сборке этого Android-приложения. Код сборки может включить их в APK.' : 'Значения зашифрованы и после сохранения не показываются. Передаются только при выкладке этого приложения; в сборки не попадают.')}</p>
    {error && <p role="alert" className="error">{t(error)}</p>}
    {notice && <p role="status">{notice}</p>}
    {listing && !listing.configured && <p role="status">{t('Настройте ключ шифрования секретов Infra Hub')}</p>}
    <ul>{listing?.items.map(secret => <li key={secret.name}><code>{secret.name}</code> · •••••••• <button type="button" className="secondary" disabled={busy || disabled} onClick={() => { setName(secret.name); setValue(''); setRemoving(null) }}>{t('Заменить')}</button> <button type="button" className="secondary" disabled={busy || disabled} onClick={() => setRemoving(secret)}>{t('Удалить')}</button></li>)}</ul>
    {removing && <div role="group" aria-label={t('Удаление секрета')}><p>{t('Удалить секрет из следующих выпусков?')} <code>{removing.name}</code></p><button disabled={busy || disabled} onClick={() => void save(removing.name, true)}>{t('Удалить')}</button> <button className="secondary" disabled={busy} onClick={() => setRemoving(null)}>{t('Отмена')}</button></div>}
    <form autoComplete="off" onSubmit={e => { e.preventDefault(); void save(name, false) }}>
      <label>{t('Имя переменной')}<input value={name} onChange={e => { setName(e.target.value); setValue('') }} required pattern="[A-Z_][A-Z0-9_]{0,127}" maxLength={128} autoComplete="off" spellCheck={false}/></label>
      <label>{t('Новое значение')}<input type="password" value={value} onChange={e => setValue(e.target.value)} autoComplete="new-password" maxLength={8192} spellCheck={false}/></label>
      <button disabled={busy || disabled || !listing?.configured || !name}>{t('Сохранить секрет')}</button>
      {disabled && <p className="muted">{t('Дождитесь завершения выпуска перед изменением секретов')}</p>}
    </form>
  </details>
}
