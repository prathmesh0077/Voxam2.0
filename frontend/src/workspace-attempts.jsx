import React from 'react'
import {api, date, readable} from './api'
import {Notice, useResource} from './main'

const REVIEWABLE = ['CLOSING','EVALUATED','FINALIZED','INTERRUPTED']

export function WorkspaceAttempts({kind, teacher}) {
  const results = kind === 'results'
  const title = results ? 'Results' : 'History'
  const {data,error} = useResource(() => api('/'+kind),[kind],5000)
  return <section aria-labelledby="workspace-attempts-title">
    <div className="page-title"><h1 id="workspace-attempts-title">{title}</h1></div>
    <Notice error>{error}</Notice>
    {!data && !error && <p role="status" className="muted">Loading {title.toLowerCase()}…</p>}
    {data?.length === 0 && <div className="panel empty">
      <p>{results ? 'No final marks have been released yet.' : 'No vivas have been started yet.'}</p>
    </div>}
    <div className="stack">{data?.map(attempt => {
      const timestamp = results ? attempt.finalized_at : attempt.started_at
      return <article className="panel workspace-attempt" key={attempt.id}>
        <div>
          <h2>{attempt.title}</h2>
          <p className="muted">{attempt.class_name}{teacher && ' · '+attempt.student_name}</p>
        </div>
        <div className="workspace-attempt-details">
          {results ? <strong className="workspace-mark">{attempt.final_mark} / 100</strong> :
            <span className="chip">{readable(attempt.state)}</span>}
          <time className="muted" dateTime={timestamp}>{date(timestamp)}</time>
        </div>
        {teacher ? REVIEWABLE.includes(attempt.state) &&
          <a className="workspace-attempt-link" href={'/reviews/'+attempt.id+'?from='+kind}>Open review</a> :
          <a className="workspace-attempt-link" href={'/attempts/'+attempt.id}>{results ? 'View result' : 'Open attempt'}</a>}
      </article>
    })}</div>
  </section>
}
