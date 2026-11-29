import React, {useState} from 'react'
import {api, date, readable} from './api'
import {Field, Form, Notice, useResource} from './main'
import {Review, Roster} from './review'
import {Avatar} from './profile'

export function Classroom({id,user}) {
  const teacher = user.role === 'TEACHER'
  const student = user.role === 'STUDENT'
  const [tab, setTab] = useState('Evaluations')
  const [revision, setRevision] = useState(0)
  const [message, setMessage] = useState('')
  const [error, setError] = useState('')
  const [review, setReview] = useState(null)
  const [create, setCreate] = useState(null)
  const refresh = () => setRevision(value => value + 1)
  const classroom = useResource(() => api('/classes/'+id),[id])
  const evaluations = useResource(() => api('/classes/'+id+'/evaluations'),[id,revision],5000)
  const materials = useResource(() => api('/classes/'+id+'/materials'),[id,revision],3000)
  async function action(run) {
    setError('')
    try {await run()}
    catch (failure) {setError(failure.message)}
  }
  if (classroom.error) return <Notice error>{classroom.error}</Notice>
  if (!classroom.data) return <p>Opening class…</p>
  if (review) return <Review id={review} back={() => setReview(null)}/>
  const item = classroom.data
  const tabs = ['Evaluations', student ? 'My project' : 'Materials', ...(!student ? ['Roster'] : [])]
  const pending = (materials.data || []).find(material => material.kind === 'PROJECT')
  return <>
    <a className="back" href="/classes">All classes</a>
    <div className={'class-hero color-'+item.color}><span className="banner-print" aria-hidden="true"/>
      <div><p className="profile-identity"><Avatar profile={{...item,name:item.teacher}} size="small"/>{item.section} · {item.teacher}</p><h1>{item.name}</h1></div></div>
    <nav className="tabs" aria-label="Class sections">
      {tabs.map(value => <button key={value} aria-current={value === tab ? 'page' : undefined} onClick={() => {
        setTab(value); setMessage(''); setError('')
      }}>{value}</button>)}
    </nav>
    <Notice>{message}</Notice><Notice error>{error || evaluations.error || materials.error}</Notice>
    {tab === 'Evaluations' && <section>
      <div className="section-title"><h2>Evaluations</h2>
        {teacher && <button className="primary" onClick={() => setCreate(create ? null : {})} aria-expanded={!!create}>+ Schedule evaluation</button>}</div>
      {create && <EvaluationForm key={create.id ?? "new"} draft={create} materials={materials.data || []} run={async body => {
        if (create.id) await api('/evaluations/'+create.id,'PATCH',body)
        else await api('/classes/'+id+'/evaluations','POST',body)
        setCreate(null); setMessage('Evaluation draft saved. Publish it to make it visible to students.'); refresh()
      }}/>}
      <div className="stack">{evaluations.data?.map(evaluation => <article className="panel evaluation" key={evaluation.id}>
        <div className="section-title"><div>
          <span className="chip">{student && evaluation.attempt_state ? readable(evaluation.attempt_state) :
            teacher && !evaluation.published ? 'Draft' : evaluation.accepting ? 'Open' : 'Scheduled'}</span>
          <h3>{evaluation.title}</h3>
          <p className="muted">{date(evaluation.opens_at)} – {date(evaluation.closes_at)}</p>
          <p>{evaluation.requires_project ? 'Project' : ''}{evaluation.requires_project && evaluation.syllabus_id ? ' + ' : ''}
            {evaluation.syllabus_id ? 'Syllabus' : ''} · {Math.ceil(evaluation.cap_seconds / 60)} min maximum</p>
        </div>
        {student && (evaluation.attempt_id || evaluation.accepting) && <button className="secondary" onClick={() =>
          action(async () => {
            const attempt = evaluation.attempt_id || (await api('/evaluations/'+evaluation.id+'/attempts','POST')).id
            location.assign('/attempts/'+attempt)
          })} disabled={!evaluation.attempt_id && evaluation.requires_project && pending?.status !== 'READY'}>
          {evaluation.attempt_state === 'FINALIZED' ? 'View final mark' : evaluation.attempt_id ? 'Open attempt' : 'Set up viva'}
        </button>}
        {teacher && !evaluation.published && <div className="actions"><button className="text-button" onClick={() => action(async () => {
          setCreate(await api('/evaluations/'+evaluation.id+'/draft'))
        })}>Edit draft</button><button className="secondary" onClick={() => action(async () => {
          await api('/evaluations/'+evaluation.id+'/publish','POST'); refresh()
        })}>Publish</button></div>}
        </div>
        {teacher && evaluation.published && <AttemptList id={evaluation.id} open={setReview}/>}
        {student && evaluation.accepting && !evaluation.attempt_id && evaluation.requires_project && pending?.status !== 'READY'
          && <p className="muted">Submit a project and wait for analysis before starting.</p>}
      </article>)}</div>
      {evaluations.data?.length === 0 && <div className="panel empty"><p>No evaluations scheduled.</p></div>}
    </section>}
    {tabs.indexOf(tab) === 1 && <section>
      <h2>{student ? 'My project' : 'Study materials'}</h2>
      {(student || teacher) && <section className="panel">
        <Form button={student ? 'Submit project' : 'Upload material'} run={async (fields, form) => {
          if (!fields.get('file')?.size) fields.delete('file')
          await api('/classes/'+id+(student ? '/submissions' : '/materials'),'POST',fields)
          form.reset(); setMessage('Upload received. Analysis runs on this laptop.'); refresh()
        }}>
          {student && <Field label="Public GitHub URL" type="url" name="url" placeholder="https://github.com/owner/repository"/>}
          <Field label={student ? 'Or upload a ZIP' : 'PDF or PowerPoint'} type="file" name="file"
            accept={student ? '.zip' : '.pdf,.pptx'} required={!student}/>
        </Form>
      </section>}
      <div className="stack">{materials.data?.filter(material => !student || material.kind === 'PROJECT')
        .map(material => <MaterialRow key={material.id} material={material}/>)}</div>
    </section>}
    {tab === 'Roster' && <Roster id={id} user={user} notify={setMessage}/>}
  </>
}

function AttemptList({id,open}) {
  const {data,error} = useResource(() => api('/evaluations/'+id+'/attempts'),[id],5000)
  return <details><summary>Student attempts{data ? ' · ' + data.length : ''}</summary>
    <Notice error>{error}</Notice>
    <ul className="plain-list">{data?.map(item => <li key={item.id}>
      <div className="profile-identity"><Avatar profile={item} size="small"/><span>{item.name} <small className="muted">· {readable(item.state)}</small></span></div>
      {['EVALUATED','FINALIZED','INTERRUPTED','CLOSING'].includes(item.state)
        && <button className="text-button" onClick={() => open(item.id)}>Open review</button>}
    </li>)}</ul>
  </details>
}

function MaterialRow({material}) {
  const [preview,setPreview] = useState('')
  const [error,setError] = useState('')
  return <article className="panel">
    <div className="section-title"><div><h3>{material.label}</h3>
      <p className="muted">{readable(material.kind)} · {readable(material.status)}</p></div>
    {material.status === 'READY' && <button className="secondary" onClick={async () => {
      try {setPreview(preview ? '' : (await api('/materials/'+material.id+'/preview')).text); setError('')}
      catch (failure) {setError(failure.message)}
    }}>{preview ? 'Hide preview' : 'Preview text'}</button>}</div>
    <Notice error>{material.error || error}</Notice>
    {preview && <pre>{preview}</pre>}
  </article>
}

function localTime(days, value) {
  const now = new Date(value || Date.now() + days * 86400000)
  return new Date(now.getTime() - now.getTimezoneOffset() * 60000).toISOString().slice(0,16)
}

function EvaluationForm({materials,run,draft}) {
  const [count,setCount] = useState(draft.criteria?.length ?? 2)
  return <section className="panel">
    <Form button="Save draft" run={fields => run({
      title: fields.get('title'), opensAt: new Date(fields.get('opens')).toISOString(),
      closesAt: new Date(fields.get('closes')).toISOString(), requiresProject: fields.has('project'),
      syllabusId: Number(fields.get('syllabus')) || null, passMark: Number(fields.get('pass')),
      initialSeconds: Number(fields.get('initial')) * 60, capSeconds: Number(fields.get('cap')) * 60,
      difficulty: Number(fields.get('difficulty')), difficultyFloor: Number(fields.get('floor')),
      criteria: Array.from({length:count}, (_,i) => ({label:fields.get('label'+i),
        description:fields.get('descriptor'+i),points:Number(fields.get('points'+i))})),
    })}>
      <Field label="Evaluation title" name="title" defaultValue={draft.title} required/>
      <div className="form-grid">
        <Field label="Opens" type="datetime-local" name="opens" defaultValue={localTime(0,draft.opens_at)} required/>
        <Field label="Closes" type="datetime-local" name="closes" defaultValue={localTime(7,draft.closes_at)} required/>
      </div>
      <label className="check"><input name="project" type="checkbox" defaultChecked={draft.requires_project ?? true}/> Use each student’s class project</label>
      <Field label="Study material"><select name="syllabus" defaultValue={draft.syllabus_id ?? ""}><option value="">No syllabus selected</option>
        {materials.filter(item => item.status === 'READY' && item.kind === 'SYLLABUS').map(item =>
          <option key={item.id} value={item.id}>{item.label}</option>)}</select></Field>
      <div className="form-grid">
        <Field label="Pass mark out of 100" name="pass" type="number" defaultValue={draft.pass_mark ?? 50} min={1} max={100} required/>
        <Field label="Initial minutes" name="initial" type="number" defaultValue={draft.initial_seconds ? draft.initial_seconds / 60 : 7} min={1} max={60} required/>
        <Field label="Maximum minutes" name="cap" type="number" defaultValue={draft.cap_seconds ? draft.cap_seconds / 60 : 12} min={1} max={90} required/>
        <Difficulty initial={draft.difficulty}/>
        <Field label="Minimum difficulty (1–5)" name="floor" type="number" defaultValue={draft.difficulty_floor ?? 1} min={1} max={5} required/>
      </div>
      <h3>Scoring rubric</h3><p className="muted">Criteria must add up to 100 points.</p>
      {Array.from({length:count},(_,i) => <fieldset key={i}><legend>Criterion {i+1}</legend>
        <div className="form-grid"><Field label="Name" name={'label'+i} defaultValue={draft.criteria?.[i]?.label ?? ['Understanding','Application'][i]} required/>
          <Field label="Points" name={'points'+i} type="number" defaultValue={draft.criteria?.[i]?.points ?? (i < 2 ? 50 : undefined)} min={1} max={100} required/></div>
        <Field label="What the answer should demonstrate"><textarea name={'descriptor'+i} rows={2}
          defaultValue={draft.criteria?.[i]?.description ?? ['Explain the design and why the main components are needed.','Apply the concepts to a concrete example, including trade-offs.'][i]} required/></Field>
      </fieldset>)}
      <div className="actions"><button type="button" className="text-button" disabled={count >= 12} onClick={() => setCount(count+1)}>Add criterion</button>
        <button type="button" className="text-button" disabled={count <= 1} onClick={() => setCount(count-1)}>Remove last</button></div>
    </Form>
  </section>
}

function Difficulty({initial = 3}) {
  const [value,setValue] = useState(initial)
  return <Field label={'Starting difficulty · '+value}><input name="difficulty" type="range" min="1" max="5" value={value}
    onChange={event => setValue(Number(event.target.value))}/></Field>
}
