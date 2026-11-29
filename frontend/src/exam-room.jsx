import React, {useEffect,useRef,useState} from 'react'
import {api,readable} from './api'
import {Notice, Field} from './main'
import {Recorder} from './pcm'
import {ExaminerAvatar} from './examiner-avatar'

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
  const [recordStarted,setRecordStarted] = useState(null)
  const [reviewOpen,setReviewOpen] = useState(false)
  const [edited,setEdited] = useState(null)
  const [endAction,setEndAction] = useState(null)
  const [speaking,setSpeaking] = useState(false)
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
  const answerPlayer = useRef()
  const departure = useRef()
  const playback = useRef()
  const requesting = useRef(false)
  const version = useRef(0)
  const taskLock = useRef(false)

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
    const current = callback => () => {if (player.current === audio) callback()}
    audio.onplaying = current(() => setSpeaking(true))
    for (const event of ['pause','waiting','emptied','seeking']) {
      audio.addEventListener(event,current(() => setSpeaking(false)))
    }
    audio.onended = current(() => {setSpeaking(false); ready(turn.id)})
    const unavailable = current(() => {setAudioBlocked(true); setReading(false); setSpeaking(false)})
    audio.onerror = unavailable
    audio.play().catch(unavailable)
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
    if (snap.state === 'PAUSED') {
      recorder.current?.stop().catch(() => {})
      setRecording(false)
      setReviewOpen(true)
      playback.current = undefined
    } else if (!LIVE.includes(snap.state) || turn?.status !== 'READY') {
      recorder.current?.cancel()
      recorder.current = null
      setRecording(false)
    }
    if (!LIVE.includes(snap.state) || turn?.status !== 'READY') {
      player.current?.pause()
      setReading(false)
      setSpeaking(false)
    }
    if (!['SETUP',...ACTIVE].includes(snap.state) && document.fullscreenElement) document.exitFullscreen().catch(() => {})
  },[snap?.state,turn?.status])

  useEffect(() => {
    setAnswer('')
    setEdited(null)
    setReviewOpen(false)
    setRecordStarted(null)
    setNotice('')
  },[turn?.id,turn?.recording_take])

  useEffect(() => {
    if (edited === null || turn?.status !== 'READY') return
    const timer = setTimeout(() => {
      api('/turns/'+turn.id+'/draft?take='+turn.recording_take,'PUT',{answer:edited}).catch(() => {})
    },500)
    return () => clearTimeout(timer)
  },[edited,turn?.id,turn?.recording_take,turn?.status])

  async function task(work) {
    if (taskLock.current) return
    taskLock.current = true
    setBusy(true);setError('')
    try {await work()}
    catch (failure) {
      setError(failure.name === 'NotAllowedError' ? 'Access was denied. Check the browser’s microphone or fullscreen permissions.' :
        failure.message || 'The action did not complete.')
    } finally {setBusy(false);taskLock.current = false}
  }

  async function enter(start) {
    await document.documentElement.requestFullscreen()
    const order = Date.now()
    const state = await api(path+(start ? '/start' : '/resume'),'POST',{
      fullscreen:!!document.fullscreenElement,voice,consent,devices:mic && speaker,
    })
    if (!start) {
      playback.current = undefined
      setNotice('Your saved audio is available to review. You can continue recording if needed.')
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

  const transcript = turn?.live_transcript || ''
  const finalText = edited ?? turn?.answer_draft ?? transcript
  const turnPath = turn ? '/turns/'+turn.id : ''
  const takeQuery = '?take='+turn?.recording_take

  async function startRecording() {
    answerPlayer.current?.pause()
    let sequence = turn.next_part
    const current = await Recorder.open(async bytes => {
      await api(turnPath+'/audio-parts/'+sequence+takeQuery,'PUT',bytes,'audio/wav')
      sequence++
    }, () => task(async () => {
      setNotice('The microphone disconnected. Review the audio saved so far.')
      await stopRecording()
    }))
    try {
      await api(turnPath+'/recording/start','POST')
      recorder.current = current
      current.start()
      setRecordStarted(Date.now()-turn.next_part*1000)
      setRecording(true)
      setReviewOpen(false)
    } catch (failure) {current.cancel(); throw failure}
  }

  async function stopRecording() {
    setRecording(false)
    setReviewOpen(true)
    const current = recorder.current
    if (current) {
      try {
        await current.stop()
      } catch (failure) {
        if (live.current?.state === 'PAUSED' || network) throw failure
        await api(turnPath+'/recording/start','POST')
        await current.stop()
      }
      recorder.current = null
    }
    await api(turnPath+'/recording/stop'+takeQuery,'POST')
    refresh()
  }

  async function resetRecording() {
    const order = Date.now()
    const view = await api(turnPath+'/recording/reset'+takeQuery,'POST')
    recorder.current?.cancel()
    recorder.current = null
    apply(view,order)
    setEdited(null)
    setReviewOpen(false)
  }

  function voiceAnswer() {
    const value = edited ?? turn.answer_draft
    return value == null ? {take:turn.recording_take} : {take:turn.recording_take,answer:value}
  }

  async function finish() {
    if (snap.voice && recorder.current) await stopRecording()
    await api(turnPath+'/finish','POST',snap.voice ? voiceAnswer() : {answer})
    refresh()
  }

  async function endViva(action) {
    if (action === 'submit' && snap.voice && recorder.current && LIVE.includes(snap.state)) await stopRecording()
    const body = {action}
    if (turn?.status === 'READY' && action === 'submit') {
      Object.assign(body,{turnId:turn.id},snap.voice ? voiceAnswer() : {answer})
    }
    const order = Date.now()
    apply(await api(path+'/end','POST',body),order)
    setEndAction(null)
  }

  const remaining = snap ? snap.remaining_ms - (snap.running && !network ? Math.max(0,time-snap.received) : 0) : 0
  useEffect(() => {
    if (turn?.status === 'READY' && snap.running && remaining <= 0 && !network && !busy &&
        (recording || recorder.current || turn.next_part || !snap.voice && answer.trim())) task(finish)
  },[remaining,recording,busy,turn?.status])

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
        <div className="examiner-heading">
          <ExaminerAvatar speaking={speaking}/>
          <div><p className="eyebrow">AI examiner · Question {turn.position}</p>
            {turn.question && <h2>{turn.question}</h2>}
          </div>
        </div>
        {snap.stalled && <><Notice error>The examiner is temporarily unavailable. Your saved work is safe.</Notice>
          <button className="secondary" disabled={busy} onClick={() => task(async () => {await api(path+'/retry','POST'); refresh()})}>Retry examiner</button></>}
        {!snap.stalled && stages[turn.status] && <p role="status">{stages[turn.status]}…</p>}
        {turn.status === 'READY' && LIVE.includes(snap.state) && <>
          {(audioBlocked || turn.audio_fallback) && <Notice>Audio playback is unavailable. You can read the question here.</Notice>}
          {audioBlocked && <div className="actions"><button onClick={() => play(turn)}>Play question</button>
            <button onClick={() => ready(turn.id)}>Continue with text</button></div>}
          {reading && <p role="status">Playing question…</p>}
          <Field label="Examiner language"><select value={turn.language} disabled={busy || recording || reading || !!turn.next_part || !snap.running}
            onChange={event => task(async () => {
              await api('/turns/'+turn.id+'/language','POST',{language:event.target.value}); refresh()
            })}>{Object.entries(LANGUAGES).map(([code,label]) => <option key={code} value={code}>{label}</option>)}</select></Field>
          {snap.voice ? <>
            <Field label="Final answer text"><textarea rows={5} maxLength={6000} value={finalText}
              placeholder="Your speech transcript will appear here. You can edit it at any time."
              aria-describedby="transcription-mode" onChange={event => setEdited(event.target.value)}/></Field>
            <p className="muted" id="transcription-mode">{edited !== null || turn.answer_draft != null
              ? 'Your edits are kept. New speech appears in the speech transcript below.'
              : 'Live speech recognition fills in your answer as you speak.'}</p>
            {turn.recognition_unavailable && <Notice error>Speech recognition is temporarily unavailable. Recording continues and you can type your answer.</Notice>}
            {(transcript || recording) && <details className="voice-transcript">
              <summary>View speech transcript</summary>
              <blockquote dir="auto">{transcript || 'Waiting for speech recognition…'}</blockquote>
              {transcript && <button type="button" className="text-button" onClick={() => setEdited(transcript)}>Copy speech transcript to answer</button>}
            </details>}
            <div className="actions">
              {recording ? <>
                <span className="recording-status is-active"><span>Recording</span>
                  <span aria-label="Recording duration">{clock(time-(recordStarted ?? time))}</span></span>
                <button className="primary" disabled={busy} onClick={() => task(stopRecording)}>Stop and review</button>
              </> : recorder.current ? <button className="secondary" disabled={busy || network || !snap.running}
                onClick={() => task(stopRecording)}>Save recording for review</button> :
                <button className={turn.next_part ? 'secondary' : 'primary'}
                  disabled={busy || !snap.running || network || !document.fullscreenElement}
                  onClick={() => task(startRecording)}>{turn.next_part ? 'Continue recording' : 'Start recording'}</button>}
            </div>
            {(!recording && (reviewOpen || turn.next_part > 0)) && <div className="voice-review">
              {turn.next_part > 0 && <>
                <span className="muted">Review your recording and final text before submitting.</span>
                <audio controls preload="metadata" ref={answerPlayer} aria-label="Review your complete recording"
                  src={'/api'+turnPath+'/answer-audio?v='+turn.recording_take+'-'+turn.next_part}/>
                <div className="actions">
                  <button className="primary" disabled={busy || network || !snap.running || !document.fullscreenElement}
                    onClick={() => task(finish)}>Submit answer</button>
                  <button className="text-button" disabled={busy || network || !snap.running}
                    onClick={() => task(resetRecording)}>Discard and re-record</button>
                </div>
              </>}
            </div>}
          </> : <>
            <Field label="Your answer"><textarea rows={5} maxLength={6000} value={answer}
              onChange={event => setAnswer(event.target.value)}/></Field>
            <button className="primary" disabled={busy || !snap.running || network || !document.fullscreenElement || !answer.trim()}
              onClick={() => task(finish)}>Submit answer</button>
          </>}
        </>}
      </section>}
      <section className="end-viva" aria-label="End the viva early">
        {!endAction ? <div className="actions">
          <button className="text-button" disabled={busy || network} onClick={() => task(async () => {
            if (snap.voice && recorder.current && LIVE.includes(snap.state)) await stopRecording()
            setEndAction('submit')
          })}>Submit viva early</button>
          <button className="text-button" disabled={busy || network} onClick={() => setEndAction('give_up')}>Give up</button>
        </div> : <div className="panel" role="group" aria-label="Confirm ending the viva">
          <h2>{endAction === 'submit' ? 'Submit the viva now?' : 'Give up on this viva?'}</h2>
          <p>{endAction === 'submit' ? 'Your saved answers and current answer will be sent for assessment. You cannot resume after submitting.'
            : 'Your submitted answers will be kept. Your current unsubmitted recording and edits will be discarded.'}</p>
          <div className="actions">
            <button className="primary" disabled={busy || network} onClick={() => task(() => endViva(endAction))}>
              {endAction === 'submit' ? 'Submit viva' : 'Confirm giving up'}</button>
            <button className="text-button" disabled={busy} onClick={() => setEndAction(null)}>Keep working</button>
          </div>
        </div>}
      </section>
    </>}
    {!setup && !active && <section className="panel">
      <h2>{snap.state === 'FINALIZED' ? 'Final mark' : snap.state === 'INTERRUPTED' ? 'Attempt interrupted' :
        snap.reason === 'focus_limit' ? 'Exam terminated' : snap.reason === 'gave_up' ? 'Viva ended' : 'Exam submitted'}</h2>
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
