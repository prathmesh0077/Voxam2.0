import React, {useEffect,useRef,useState} from 'react'
import {api,readable} from './api'
import {Notice, Field} from './main'
import {Recorder} from './pcm'

const LIVE = ['IN_PROGRESS','EXTENDED']
const ACTIVE = [...LIVE,'PAUSED']
const LANGUAGES = {
  'en-IN':'English','hi-IN':'Hindi','mr-IN':'Marathi','bn-IN':'Bengali','ta-IN':'Tamil',
  'te-IN':'Telugu','gu-IN':'Gujarati','kn-IN':'Kannada','ml-IN':'Malayalam','pa-IN':'Punjabi','od-IN':'Odia',
}
const stages = {
  QUESTION:'Preparing question', TTS:'Preparing playback', TRANSLATE:'Changing examiner language',
  TRANSCRIBE:'Transcribing answer', GRADE:'Assessing answer', SCORED:'Saving assessment',
}
function clock(ms) {
  const seconds = Math.ceil(Math.max(0,ms)/1000)
  return Math.floor(seconds / 60) + ':' + String(seconds%60).padStart(2,'0')
}

export function ExamRoom({id}) {
  const path = '/attempts/'+id
  const [snap,setSnap] = useState()
  const [error,setError] = useState('')
  const [network,setNetwork] = useState(false)
  const [notice,setNotice] = useState('')
  const [busy,setBusy] = useState(false)
  const [recording,setRecording] = useState(false)
  const [voice,setVoice] = useState(true)
  const [mic,setMic] = useState(false)
  const [speaker,setSpeaker] = useState(false)
  const [consent,setConsent] = useState(false)
  const [answer,setAnswer] = useState('')
  const [audioBlocked,setAudioBlocked] = useState(false)
  const [reading,setReading] = useState(false)
  const [time,setTime] = useState(Date.now())
  const live = useRef()
  const player = useRef()
  const recorder = useRef()
  const departure = useRef()
  const playback = useRef()
  const requesting = useRef(false)
  const version = useRef(0)

  function apply(state, order) {
    if (order < version.current) return
    version.current = order
    const current = {...state,received:Date.now()}
    live.current = current
    setSnap(current)
  }

  async function refresh() {
    if (requesting.current) return
    requesting.current = true
    const order = Date.now()
    try {
      let view
      if (ACTIVE.includes(live.current?.state)) {
        if (departure.current && !departure.current.sent) {
          const event = departure.current
          await api(path+'/events','POST',event.body)
          event.sent = true
          if (event.returned && departure.current === event) departure.current = undefined
        }
        view = await api(path+'/heartbeat','POST')
      } else view = await api(path)
      apply(view,order)
      setNetwork(false)
    } catch (failure) {
      setNetwork(true)
      if (!live.current) setError(failure.message)
    } finally {requesting.current = false}
  }

  useEffect(() => {
    refresh()
    const poll = setInterval(refresh,1200)
    const display = setInterval(() => setTime(Date.now()),300)
    function event(kind) {
      if (!ACTIVE.includes(live.current?.state) || departure.current) return
      departure.current = {body:{kind,key:crypto.randomUUID()},sent:false,returned:false}
      refresh()
    }
    function returning() {
      if (!document.fullscreenElement || document.hidden || !document.hasFocus() || !departure.current) return
      if (departure.current.sent) departure.current = undefined
      else departure.current.returned = true
    }
    const fullscreen = () => document.fullscreenElement ? returning() : event('fullscreen_exit')
    const visibility = () => document.hidden ? event('page_hidden') : returning()
    const blur = () => event('window_blur')
    document.addEventListener('fullscreenchange',fullscreen)
    document.addEventListener('visibilitychange',visibility)
    window.addEventListener('blur',blur)
    window.addEventListener('focus',returning)
    return () => {
      clearInterval(poll); clearInterval(display)
      document.removeEventListener('fullscreenchange',fullscreen)
      document.removeEventListener('visibilitychange',visibility)
      window.removeEventListener('blur',blur)
      window.removeEventListener('focus',returning)
      recorder.current?.cancel()
      player.current?.pause()
    }
  },[id])

  async function ready(turnId) {
    try {
      await api('/turns/'+turnId+'/ready','POST')
      setReading(false)
      setAudioBlocked(false)
      refresh()
    } catch (failure) {setError(failure.message)}
  }

  function play(turn) {
    setAudioBlocked(false)
    if (!turn.has_audio) {ready(turn.id); return}
    player.current?.pause()
    const audio = new Audio('/api/turns/'+turn.id+'/question-audio?v='+turn.language)
    player.current = audio
    setReading(true)
    audio.onended = () => ready(turn.id)
    audio.onerror = () => {setAudioBlocked(true); setReading(false)}
    audio.play().catch(() => {setAudioBlocked(true); setReading(false)})
  }

  const turn = snap?.turn
  useEffect(() => {
    if (!turn || turn.status !== 'READY' || !LIVE.includes(snap.state) || !document.fullscreenElement) return
    const key = turn.id+'-'+turn.language
    if (playback.current === key) return
    playback.current = key
    play(turn)
  },[turn?.id,turn?.status,turn?.language,snap?.state])

  useEffect(() => {
    if (!snap) return
    if (!LIVE.includes(snap.state) || turn?.status !== 'READY') {
      if (recording) {
        recorder.current?.cancel()
        recorder.current = null
        setRecording(false)
      }
      player.current?.pause()
      setReading(false)
      if (snap.state === 'PAUSED') playback.current = undefined
    }
    if (!['SETUP',...ACTIVE].includes(snap.state) && document.fullscreenElement) document.exitFullscreen().catch(() => {})
  },[snap?.state,turn?.status])

  useEffect(() => {setAnswer('');setNotice('')},[turn?.id])

  async function task(work) {
    setBusy(true);setError('')
    try {await work()}
    catch (failure) {setError(failure.message || 'The action did not complete.')}
    finally {setBusy(false)}
  }

  async function enter(start) {
    await document.documentElement.requestFullscreen()
    const order = Date.now()
    const state = await api(path+(start ? '/start' : '/resume'),'POST',{
      fullscreen:!!document.fullscreenElement,voice,consent,devices:mic && speaker,
    })
    if (!start) {
      playback.current = undefined
      setNotice('Continue the current answer. Repeat any part that was not saved.')
    }
    apply(state,order)
    if (state.turn?.status === 'READY') {
      playback.current = state.turn.id+'-'+state.turn.language
      play(state.turn)
    }
  }

  async function micTest() {
    const stream = await navigator.mediaDevices.getUserMedia({audio:true})
    const context = new AudioContext()
    try {
      const meter = context.createAnalyser()
      context.createMediaStreamSource(stream).connect(meter)
      await context.resume()
      const samples = new Float32Array(meter.fftSize)
      let detected = false
      for (let sample = 0; sample < 20; sample++) {
        await new Promise(resolve => setTimeout(resolve,100))
        meter.getFloatTimeDomainData(samples)
        if (samples.some(value => Math.abs(value) > 0.018)) {detected = true; break}
      }
      if (!detected) throw new Error('No speech detected. Speak during the microphone test.')
      setMic(true)
    } finally {stream.getTracks().forEach(track => track.stop()); await context.close()}
  }

  async function soundTest() {
    const context = new AudioContext()
    await context.resume()
    const tone = context.createOscillator()
    const gain = context.createGain()
    tone.frequency.value = 440
    gain.gain.value = 0.12
    tone.connect(gain).connect(context.destination)
    tone.start()
    tone.stop(context.currentTime+0.35)
    tone.onended = () => context.close()
    setNotice('If you heard the tone, confirm your speaker below.')
  }

  async function startRecording() {
    let sequence = turn.next_part
    const current = await Recorder.open(async bytes => {
      await api('/turns/'+turn.id+'/audio-parts/'+sequence,'PUT',bytes,'audio/wav')
      sequence++
    })
    try {
      await api('/turns/'+turn.id+'/recording/start','POST')
      recorder.current = current
      current.start()
      setRecording(true)
    } catch (failure) {current.cancel(); throw failure}
  }

  async function finish() {
    const current = recorder.current
    if (current) {
      setRecording(false)
      await current.stop()
      recorder.current = null
    }
    await api('/turns/'+turn.id+'/finish','POST',snap.voice ? {} : {answer})
    refresh()
  }

  const remaining = snap ? snap.remaining_ms - (snap.running && !network ? Math.max(0,time-snap.received) : 0) : 0
  useEffect(() => {
    if (recording && remaining <= 0) task(finish)
  },[remaining,recording])

  if (!snap) return <main className="exam-page"><Notice error>{error}</Notice><p>Opening the exam room…</p><a href="/classes">Back to classes</a></main>
  const setup = snap.state === 'SETUP'
  const active = ACTIVE.includes(snap.state)
  return <main className="exam-page">
    {(setup || !active) && <a className="back" href="/classes">Back to classes</a>}
    <header className="section-title"><div><p className="eyebrow">Voxam exam room</p><h1>{snap.title}</h1></div>
      {active && <span className="timer" aria-label="Time remaining">{clock(remaining)}</span>}</header>
    <Notice error>{error}</Notice>
    <Notice error={network}>{network ? 'Connection interrupted. Your saved recording stays in Voxam.' : notice}</Notice>
    {setup && <section className="panel">
      <h2>Get ready</h2><p>Stay in fullscreen and keep this window focused. The third departure ends the attempt. Your teacher can review these events.</p>
      {snap.text_rehearsal && <Field label="Answer format"><select value={voice ? 'voice' : 'text'} onChange={event => setVoice(event.target.value === 'voice')}>
        <option value="voice">Spoken viva</option><option value="text">Text rehearsal</option>
      </select></Field>}
      {voice && <><div className="actions">
        <button className="secondary" disabled={busy} onClick={() => task(micTest)}>{mic ? 'Microphone passed' : 'Test microphone'}</button>
        <button className="secondary" disabled={busy} onClick={() => task(soundTest)}>Play test tone</button>
      </div><label className="check"><input type="checkbox" checked={speaker} onChange={event => setSpeaker(event.target.checked)}/>I heard the test tone</label></>}
      <label className="check"><input type="checkbox" checked={consent} onChange={event => setConsent(event.target.checked)}/>
        <span>I agree to the exam rules. My teacher can access recent audio for 30 days. Sarvam processes voice and Groq evaluates selected material and answers.</span></label>
      <button className="primary" disabled={busy || !consent || voice && (!mic || !speaker)} onClick={() => task(async () => {
        try {await enter(true)}
        catch (failure) {
          if (document.fullscreenElement) await document.exitFullscreen()
          throw failure
        }
      })}>Enter fullscreen and begin</button></section>}
    {active && <>
      <p className="muted">{snap.state === 'EXTENDED' ? 'Extension' : readable(snap.state)} · {snap.incidents} of 3 focus incidents</p>
      {(snap.state === 'PAUSED' || !document.fullscreenElement) && <section className="panel">
        <h2>{snap.state === 'PAUSED' ? 'Attempt paused' : 'Return to fullscreen'}</h2>
        <button className="primary" disabled={busy || network} onClick={() => task(() => enter(false))}>Resume in fullscreen</button>
      </section>}
      {turn && <section className="panel question">
        <p className="eyebrow">Question {turn.position}</p>
        {turn.question && <h2>{turn.question}</h2>}
        {snap.stalled && <><Notice error>The examiner is temporarily unavailable. Your saved work is safe.</Notice>
          <button className="secondary" disabled={busy} onClick={() => task(async () => {await api(path+'/retry','POST'); refresh()})}>Retry examiner</button></>}
        {!snap.stalled && stages[turn.status] && <p role="status">{stages[turn.status]}…</p>}
        {turn.status === 'READY' && LIVE.includes(snap.state) && <>
          {(audioBlocked || turn.audio_fallback) && <Notice>Audio playback is unavailable. You can read the question here.</Notice>}
          {audioBlocked && <div className="actions"><button onClick={() => play(turn)}>Play question</button>
            <button onClick={() => ready(turn.id)}>Continue with text</button></div>}
          {reading && <p role="status">Playing question…</p>}
          <Field label="Examiner language"><select value={turn.language} disabled={busy || recording || reading || !snap.running}
            onChange={event => task(async () => {
              await api('/turns/'+turn.id+'/language','POST',{language:event.target.value}); refresh()
            })}>{Object.entries(LANGUAGES).map(([code,label]) => <option key={code} value={code}>{label}</option>)}</select></Field>
          {!snap.voice && <Field label="Your answer"><textarea rows={5} maxLength={6000} value={answer}
            onChange={event => setAnswer(event.target.value)}/></Field>}
          <div className="actions">
            {snap.voice && !recording && !recorder.current && <button className="primary"
              disabled={busy || !snap.running || network || !document.fullscreenElement}
              onClick={() => task(startRecording)}>{turn.next_part ? 'Continue answer' : 'Start answer'}</button>}
            {(recording || recorder.current || !snap.voice || turn.next_part > 0) && <button className="primary"
              disabled={busy || !snap.running || network || !document.fullscreenElement || !snap.voice && !answer.trim()}
              onClick={() => task(finish)}>Finish answer</button>}
            {snap.voice && <span role="status">{recording ? 'Recording · ' : ''}{turn.next_part} audio {turn.next_part === 1 ? 'part' : 'parts'} saved</span>}
          </div>
        </>}
      </section>}
    </>}
    {!setup && !active && <section className="panel">
      <h2>{snap.state === 'FINALIZED' ? 'Final mark' : snap.state === 'INTERRUPTED' ? 'Attempt interrupted' :
        snap.reason === 'focus_limit' ? 'Exam terminated' : 'Exam submitted'}</h2>
      {snap.state === 'FINALIZED' ? <p className="score">{snap.final_mark} / 100</p> :
        <p>{snap.state === 'INTERRUPTED' ? 'Ask your administrator to restore the attempt.' :
          snap.state === 'CLOSING' ? 'Your saved answer is being processed.' :
          snap.reason === 'focus_limit' ? 'The focus limit was reached. Your teacher can review the recorded answers.' :
          'Your teacher will review the assessment and release your mark.'}</p>}
      {snap.state === 'CLOSING' && snap.stalled && <button className="secondary" onClick={() => task(async () => {
        await api(path+'/retry','POST');refresh()
      })}>Retry processing</button>}
    </section>}
  </main>
}
