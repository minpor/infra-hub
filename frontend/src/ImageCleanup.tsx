import { useEffect, useState } from 'react'
import { api } from './api'
import { locale, number, t, useLanguage } from './i18n'
import './image-cleanup.css'

type Policy = { enabled: boolean; days: number; keepVersions: number; cacheGiB: number }
type Result = {
  policy: Policy; requested: boolean; running: boolean; candidates: number
  lastFinishedAt: string | null; lastError: string | null; lastCount: number | null; freedBytes: number | null
}

const path = '/image-cleanup'

export function ImageCleanup() {
  useLanguage()
  const [view, setView] = useState<Result>()
  const [draft, setDraft] = useState<Policy>()
  const [busy, setBusy] = useState(false)
  const [message, setMessage] = useState('')
  const [error, setError] = useState('')
  const waiting = view?.requested || view?.running
  const dirty = view && draft && (Object.keys(draft) as (keyof Policy)[]).some(key => draft[key] !== view.policy[key])

  useEffect(() => {
    if (busy) return
    let stopped = false
    let timer: ReturnType<typeof setTimeout>
    async function refresh() {
      try {
        const updated = await api<Result>(path)
        if (!stopped) {
          setView(updated)
          setDraft(previous => previous ?? updated.policy)
          setError('')
        }
      } catch (e) {
        if (!stopped) setError((e as Error).message)
      } finally {
        if (!stopped) timer = setTimeout(refresh, waiting ? 3000 : 30000)
      }
    }
    void refresh()
    return () => { stopped = true; clearTimeout(timer) }
  }, [busy, waiting])

  async function submit(run: boolean) {
    if (!draft || !view || busy) return
    if (run && !window.confirm(t('Удалить старые образы по сохранённым правилам? Для повторного выпуска удалённой версии потребуется новая сборка.'))) return
    setBusy(true); setMessage(''); setError('')
    try {
      const updated = await api<Result>(run ? path + '/run' : path, draft)
      setView(updated); setDraft(updated.policy)
      if (!run) setMessage('Правила хранения сохранены.')
    } catch (e) { setError((e as Error).message) } finally { setBusy(false) }
  }

  return <section className="panel runner-settings image-cleanup" aria-labelledby="cleanup-title">
    <div className="panel-heading"><div>
      <span className="eyebrow">{t('ЛОКАЛЬНЫЙ РЕЕСТР')}</span>
      <h2 id="cleanup-title">{t('Очистка образов')}</h2>
      <p className="muted">{t('Действующие версии, откат и незавершённые деплои всегда защищены.')}</p>
    </div></div>
    {error && <p role="alert" className="error">{t(error)}</p>}
    {view && draft ? <form className="project-form runner-form" onSubmit={e => { e.preventDefault(); void submit(false) }}>
      <div className="cleanup-report" aria-live="polite">
        <div><small>{t('К удалению по сохранённым правилам')}</small><strong>{waiting ? '—' : number(view.candidates, 0)}</strong></div>
        <div><small>{t('Последняя очистка')}</small><strong>{view.lastFinishedAt ? new Date(view.lastFinishedAt).toLocaleString(locale(), { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' }) : t('Ещё не запускалась')}</strong></div>
        {view.lastCount != null && <div><small>{t('Удалено образов')}</small><strong>{view.lastCount}</strong></div>}
        {view.freedBytes != null && <div><small>{t('Освобождено на диске')}</small><strong>{number(view.freedBytes / 2 ** 30, 2)} GiB</strong></div>}
      </div>
      {view.lastError && <p role="alert" className="error">{t(view.lastError)}</p>}
      <fieldset className="runner-fields" disabled={busy || waiting} onChange={() => setMessage('')}>
        <legend className="sr-only">{t('Правила хранения')}</legend>
        <div className="runner-resource-inputs">
          <label><span>{t('Срок хранения, дней')}</span>
            <input type="number" min={1} max={365} required value={draft.days || ''} onChange={e => setDraft({ ...draft, days: Number(e.target.value) })}/>
            <small>{t('Более свежие образы останутся в реестре.')}</small></label>
          <label><span>{t('Оставлять версий')}</span>
            <input type="number" min={2} max={100} required value={draft.keepVersions || ''} onChange={e => setDraft({ ...draft, keepVersions: Number(e.target.value) })}/>
            <small>{t('Минимум для каждой ветки и артефакта, а также для каждого приложения.')}</small></label>
          <label><span>{t('Кэш BuildKit, GiB')}</span>
            <input type="number" min={0} max={1024} required value={Number.isNaN(draft.cacheGiB) ? '' : draft.cacheGiB} onChange={e => setDraft({ ...draft, cacheGiB: e.target.valueAsNumber })}/>
            <small>{t('Целевой размер. Кэш за сутки сохраняется. 0 отключает очистку кэша.')}</small></label>
        </div>
        <label className="cache-option"><input type="checkbox" role="switch" checked={draft.enabled} onChange={e => setDraft({ ...draft, enabled: e.target.checked })}/>
          <span><strong>{t('Ежедневная очистка')}</strong><small>{t('Первый запуск после включения, затем раз в сутки, когда нет сборок и деплоев.')}</small></span>
          <span className="badge">{draft.enabled ? t('Включена') : t('Выключена')}</span></label>
      </fieldset>
      <p className="note">{t('После удаления образа для повторного деплоя понадобится новая сборка. Локальные копии на раннере удаляются через сутки. Журналы, файлы релизов, кэш зависимостей и серверы приложений сохраняются.')}</p>
      <div className="actions">
        <button disabled={busy || waiting || !dirty}>{t('Сохранить настройки')}</button>
        <button type="button" className="secondary" disabled={busy || waiting || dirty} onClick={() => void submit(true)}>{t('Очистить сейчас')}</button>
      </div>
      {(waiting || message) && <p role="status" className="yaml-success">{t(view.running ? 'Идёт очистка…' : view.requested ? 'Запуск запрошен. Ждём свободного раннера.' : message)}</p>}
    </form> : !error && <p className="runner-loading">{t('Загружаем настройки…')}</p>}
  </section>
}
