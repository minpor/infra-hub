import { useEffect, useId, useState } from 'react'
import { locale, number, t, useLanguage } from './i18n'

type Reading = { state: 'IDLE' | 'RUNNING' | 'PREPARING' | 'UNAVAILABLE'; cpuCores: number | null; cpuLimit: number | null; memoryBytes: number | null; memoryLimitBytes: number | null; pids: number | null; pidsLimit: number | null; oomKills: number | null; pidLimitEvents: number | null }
type Point = { id: number; observedAt: string; buildId: string | null; projectName: string | null; ref: string | null; reading: Reading }
export type RunnerHistory = { serverTime: string; intervalSeconds: number; staleAfterSeconds: number; latest: Point | null; samples: Point[] }
type Metric = 'cpu' | 'memory' | 'pids'

function percent(point: Point, metric: Metric): number | null {
  const r = point.reading
  if (r.state === 'IDLE') return 0
  if (r.state !== 'RUNNING') return null
  const [used, limit] = metric === 'cpu' ? [r.cpuCores, r.cpuLimit] : metric === 'memory' ? [r.memoryBytes, r.memoryLimitBytes] : [r.pids, r.pidsLimit]
  return used == null || limit == null || limit <= 0 ? null : used / limit * 100
}

function detail(point: Point | null, metric: Metric): string {
  if (!point) return t('Нет данных')
  const r = point.reading
  if (r.state === 'IDLE') return t('Раннер свободен')
  if (r.state !== 'RUNNING') return t('Измерение недоступно')
  if (metric === 'cpu') return r.cpuCores == null ? t('Измеряем CPU…') : `${number(r.cpuCores, 2)} / ${number(r.cpuLimit || 0, 0)} CPU`
  if (metric === 'memory') return `${number((r.memoryBytes || 0) / 2 ** 30, 2)} / ${number((r.memoryLimitBytes || 0) / 2 ** 30)} GiB`
  return `${number(r.pids || 0, 0)} / ${number(r.pidsLimit || 0, 0)}`
}

function LoadChart({ metric, label, history, now, minutes, stale }: { metric: Metric; label: string; history: RunnerHistory | null; now: number; minutes: number; stale: boolean }) {
  const id = useId().replaceAll(':', '')
  const [selectedId, setSelectedId] = useState<number | null>(null)
  const start = now - minutes * 60000
  const points = (history?.samples || []).filter(p => Date.parse(p.observedAt) >= start && Date.parse(p.observedAt) <= now)
  const top = Math.max(100, Math.ceil(Math.max(0, ...points.map(p => percent(p, metric) || 0)) / 25) * 25)
  const width = 300, height = 136, left = 31, right = 292, floor = 119, ceiling = 16
  const x = (p: Point) => left + (Date.parse(p.observedAt) - start) / (minutes * 60000) * (right - left)
  const y = (value: number) => floor - value / top * (floor - ceiling)
  const segments: { path: string; area: string }[] = []
  let group: Point[] = []
  const flush = () => {
    if (!group.length) return
    const path = group.map((p, i) => `${i ? 'L' : 'M'}${x(p).toFixed(2)},${y(percent(p, metric)!).toFixed(2)}`).join(' ')
    segments.push({ path, area: `${path} L${x(group[group.length - 1]).toFixed(2)},${floor} L${x(group[0]).toFixed(2)},${floor} Z` })
    group = []
  }
  for (const point of points) {
    if (percent(point, metric) == null) { flush(); continue }
    if (group.length && Date.parse(point.observedAt) - Date.parse(group[group.length - 1].observedAt) > (history?.intervalSeconds || 3) * 2500) flush()
    group.push(point)
  }
  flush()
  const selected = points.find(p => p.id === selectedId)
  const current = history?.latest || null
  const value = current ? percent(current, metric) : null
  const time = (date: number) => new Date(date).toLocaleTimeString(locale(), { hour: '2-digit', minute: '2-digit', second: '2-digit' })
  return <figure className={`runner-chart runner-chart-${metric} ${stale ? 'runner-chart-stale' : ''}`} aria-label={t('График нагрузки: {0}', [label])}>
    <figcaption><span className="metric-dot"/>{label}<span className="metric-limit">{t('от лимита')}</span></figcaption>
    <div className="runner-chart-value">{value == null ? '—' : <>{number(value)}<small>%</small></>}</div>
    <p className="runner-chart-detail">{detail(current, metric)}</p>
    <svg viewBox={`0 0 ${width} ${height}`} role="img" aria-label={t('{0}: история за {1} мин', [label, minutes])} tabIndex={points.length ? 0 : undefined}
      onPointerMove={event => {
        const bounds = event.currentTarget.getBoundingClientRect()
        const at = (event.clientX - bounds.left) / bounds.width * width
        const nearest = points.reduce<Point | undefined>((best, p) => !best || Math.abs(x(p) - at) < Math.abs(x(best) - at) ? p : best, undefined)
        setSelectedId(nearest?.id || null)
      }} onPointerLeave={() => setSelectedId(null)} onBlur={() => setSelectedId(null)}
      onKeyDown={event => {
        if (!['ArrowLeft', 'ArrowRight', 'Home', 'End', 'Escape'].includes(event.key)) return
        event.preventDefault()
        if (event.key === 'Escape') { setSelectedId(null); return }
        const index = points.findIndex(p => p.id === selectedId)
        const next = event.key === 'Home' ? 0 : event.key === 'End' ? points.length - 1 : Math.max(0, Math.min(points.length - 1, (index < 0 ? points.length - 1 : index) + (event.key === 'ArrowLeft' ? -1 : 1)))
        setSelectedId(points[next]?.id || null)
      }}>
      <title>{t('{0}: история за {1} мин', [label, minutes])}</title>
      <defs><linearGradient id={id} x1="0" y1="0" x2="0" y2="1"><stop offset="0%" stopColor="currentColor" stopOpacity=".2"/><stop offset="100%" stopColor="currentColor" stopOpacity=".02"/></linearGradient></defs>
      {[0, top / 2, top].map(tick => <g key={tick}><line className="chart-grid" x1={left} x2={right} y1={y(tick)} y2={y(tick)}/><text className="chart-axis" x={left - 6} y={y(tick) + 3} textAnchor="end">{number(tick, 0)}</text></g>)}
      {top > 100 && <line className="chart-capacity" x1={left} x2={right} y1={y(100)} y2={y(100)}/>}
      {segments.map((segment, i) => <g key={i}><path d={segment.area} fill={`url(#${id})`}/><path className="chart-line" d={segment.path}/></g>)}
      {points.length === 1 && percent(points[0], metric) != null && <circle cx={x(points[0])} cy={y(percent(points[0], metric)!)} r="3" fill="currentColor"/>}
      {selected && <><line className="chart-cursor" x1={x(selected)} x2={x(selected)} y1={ceiling} y2={floor}/>{percent(selected, metric) != null && <circle cx={x(selected)} cy={y(percent(selected, metric)!)} r="4" fill="currentColor"/>}</>}
    </svg>
    <div className="runner-chart-time"><span>{t('−{0} мин', [minutes])}</span><span>{t('Сейчас')}</span></div>
    <div className="runner-chart-inspect">{selected ? <>{time(Date.parse(selected.observedAt))} · {detail(selected, metric)}</> : segments.length ? t('Наведите на график для деталей') : t('Ожидаем измерения…')}</div>
  </figure>
}

export function RunnerLoad() {
  useLanguage()
  const [minutes, setMinutes] = useState(5)
  const [history, setHistory] = useState<RunnerHistory | null>(null)
  const [error, setError] = useState(false)
  const [clock, setClock] = useState({ server: Date.now(), received: Date.now() })
  const [now, setNow] = useState(Date.now())
  useEffect(() => {
    let stopped = false, loading = false
    let timer: ReturnType<typeof setTimeout>
    const controller = new AbortController()
    const load = async () => {
      if (stopped || loading) return
      clearTimeout(timer)
      if (document.hidden) { timer = setTimeout(load, 3000); return }
      loading = true
      try {
        const response = await fetch(`/api/runner/metrics?minutes=${minutes}`, { signal: AbortSignal.any([controller.signal, AbortSignal.timeout(8000)]) })
        if (!response.ok) throw new Error('Metrics unavailable')
        const value: RunnerHistory = await response.json()
        if (!stopped) { setHistory(value); setClock({ server: Date.parse(value.serverTime), received: Date.now() }); setNow(Date.now()); setError(false) }
      } catch { if (!stopped) setError(true) }
      finally { loading = false; if (!stopped) timer = setTimeout(load, 3000) }
    }
    const visible = () => { if (!document.hidden) void load() }
    void load()
    document.addEventListener('visibilitychange', visible)
    const ticker = setInterval(() => setNow(Date.now()), 1000)
    return () => { stopped = true; controller.abort(); clearTimeout(timer); clearInterval(ticker); document.removeEventListener('visibilitychange', visible) }
  }, [minutes])
  const serverNow = clock.server + now - clock.received
  const latest = history?.latest
  const stale = error || !!latest && serverNow - Date.parse(latest.observedAt) > (history?.staleAfterSeconds || 15) * 1000
  const state = latest?.reading.state
  const connected = !!latest && !stale && state !== 'UNAVAILABLE'
  const status = stale || state === 'UNAVAILABLE' ? 'Нет связи с раннером' : !latest ? 'Ожидаем измерения…' : state === 'IDLE' ? 'Раннер свободен' : state === 'PREPARING' ? 'Подготовка или публикация' : 'Сборка выполняется'
  const warning = (latest?.reading.oomKills || 0) > 0 || (latest?.reading.pidLimitEvents || 0) > 0
  return <section className="panel runner-load" aria-label={t('Нагрузка раннера')}>
    <div className="panel-heading"><div><p className="eyebrow">{t('СЕЙЧАС НА РАННЕРЕ')}</p><h2>{t('Нагрузка в реальном времени')}</h2></div><div className="runner-period" role="group" aria-label={t('Период графика')}>{[5, 15].map(value => <button key={value} type="button" aria-pressed={minutes === value} onClick={() => setMinutes(value)}>{t('{0} мин', [value])}</button>)}</div></div>
    <div className="runner-live-context"><span className={`runner-live-state ${connected ? 'connected' : ''}`}><span/>{t(status)}</span>{latest?.buildId && <a href={`#builds/${latest.buildId}`}>{latest.projectName || t('Сборка')} {latest.ref && <span>· {latest.ref}</span>} <span aria-hidden="true">↗</span></a>}</div>
    <div className="runner-charts"><LoadChart metric="cpu" label="CPU" history={history} now={serverNow} minutes={minutes} stale={stale}/><LoadChart metric="memory" label={t('Память')} history={history} now={serverNow} minutes={minutes} stale={stale}/><LoadChart metric="pids" label={t('Процессы и потоки')} history={history} now={serverNow} minutes={minutes} stale={stale}/></div>
    {(stale || state === 'UNAVAILABLE') && <p className="runner-live-warning" role="status">{t('Нет свежих измерений. На графиках сохранена история; пропуски означают отсутствие данных.')}</p>}
    {warning && <p className="runner-live-warning" role="status">{t('Во время этой сборки достигались лимиты. OOM: {0}; отказы по потокам: {1}.', [latest?.reading.oomKills || 0, latest?.reading.pidLimitEvents || 0])}</p>}
    <div className="runner-live-footer"><p>{t('Все проекты · нагрузка активного сборочного контейнера. 100% — выделенный ему лимит. Обновление каждые 3 с.')}</p><p>{latest ? <>{t('Измерено в')} <time dateTime={latest.observedAt}>{new Date(latest.observedAt).toLocaleTimeString(locale())}</time></> : t('История появится после подключения worker.')}</p></div>
  </section>
}
