import { useEffect, useState } from 'react'
import { api, type Project } from './api'
import { t } from './i18n'

export function RepositoryProvider({ project, disabled, onChanged }: { project: Project; disabled: boolean; onChanged: () => void }) {
  const [sshUrl, setSshUrl] = useState<string | null>(project.repositorySshUrl || null)
  useEffect(() => { let stopped = false; api<{ sshUrl: string | null }>(`/projects/${project.id}/repository`).then(value => { if (!stopped) setSshUrl(value.sshUrl) }).catch(() => {}); return () => { stopped = true } }, [project.id])
  const [provider, setProvider] = useState(project.sourceProvider || 'GITHUB')
  const [selected, setSelected] = useState(provider)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [message, setMessage] = useState('')
  return <div className="repository-provider">
    <label>{t('Источник репозитория')}<select value={selected} disabled={disabled || busy} onChange={e => { setSelected(e.target.value as typeof provider); setError(''); setMessage('') }}>
      <option value="GITHUB">GitHub</option><option value="INFRA_HUB">Infra Hub</option>
    </select></label>
    <p className="muted">{t(selected === 'INFRA_HUB' ? 'Самостоятельный Git-репозиторий в Infra Hub. Отправляйте изменения сюда по SSH; сборки и редактирование файлов работают без GitHub.' : 'Каждая сборка скачивает архив выбранного commit из GitHub.')}</p>
    <p className="muted">{t('При первом подключении Infra Hub импортирует ветки и теги из GitHub. Затем репозитории независимы. Выбор применяется к новым сборкам всех сценариев проекта.')}</p>
    {selected === 'INFRA_HUB' && sshUrl && <p><strong>{t('Git remote для Infra Hub')}</strong><br/><code>{sshUrl}</code></p>}
    {selected !== provider && <button type="button" disabled={disabled || busy} onClick={async () => {
      setBusy(true); setError(''); setMessage('')
      try {
        const updated = await api<Project>(`/projects/${project.id}/source-provider`, { provider: selected, expectedProvider: provider })
        setProvider(updated.sourceProvider || selected); setMessage(t('Источник репозитория сохранён.')); onChanged()
      } catch (e) { setError((e as Error).message) } finally { setBusy(false) }
    }}>{busy ? t('Подготавливаем репозиторий…') : t('Сохранить источник')}</button>}
    {error && <p className="error" role="alert">{t(error)}</p>}{message && <p role="status">{message}</p>}
  </div>
}
