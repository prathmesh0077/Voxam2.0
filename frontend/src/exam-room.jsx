import React, {useEffect,useRef,useState} from 'react'
import {api,readable} from './api'
import {Notice, Field} from './main'
import {Recorder} from './pcm'
import {ExaminerAvatar} from './examiner-avatar'
import {VoiceActivity} from './voice-activity'

const LIVE = ['IN_PROGRESS','EXTENDED']
const ACTIVE = [...LIVE,'PAUSED']
const LANGUAGES = {
  'en-IN':'English','hi-IN':'Hindi','mr-IN':'Marathi','bn-IN':'Bengali','ta-IN':'Tamil',
  'te-IN':'Telugu','gu-IN':'Gujarati','kn-IN':'Kannada','ml-IN':'Malayalam','pa-IN':'Punjabi','od-IN':'Odia',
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
  const [muted,setMuted] = useState(false)
  const [micError,setMicError] = useState('')
  const [analyser,setAnalyser] = useState(null)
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
  const micStream = useRef()
  const playbackContext = useRef()
  const playbackSource = useRef()
  const capturePending = useRef(false)
  const captureListening = useRef(false)
  const captureBlocked = useRef(false)
  const voiceDraft = useRef(null)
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
      micStream.current?.getTracks().forEach(track => track.stop())
      playbackContext.current?.close().catch(() => {})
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

  function microphoneEnabled(enabled) {
    micStream.current?.getAudioTracks().forEach(track => {track.enabled = enabled})
  }

  async function openMicrophone() {
    if (micStream.current?.getAudioTracks().some(track => track.readyState === 'live')) return micStream.current
    if (!navigator.mediaDevices?.getUserMedia) throw new Error('Microphone access requires a supported browser on localhost or HTTPS.')
    const stream = await navigator.mediaDevices.getUserMedia({
      audio:{channelCount:1,echoCancellation:true,noiseSuppression:true,autoGainControl:true},
      video:false,
    })
    micStream.current = stream
    microphoneEnabled(false)
    for (const track of stream.getAudioTracks()) track.addEventListener('ended',() => {
      if (micStream.current !== stream) return
      captureBlocked.current = true
      captureListening.current = false
      recorder.current?.stop().catch(() => {})
      setRecording(false)
      setMuted(true)
      setMicError('The microphone disconnected. Reconnect it and select Unmute microphone.')
    })
    return stream
  }

  function play(turn) {
    setAudioBlocked(false)
    microphoneEnabled(false)
    player.current?.pause()
    playbackSource.current?.disconnect()
    playbackSource.current = null
    setSpeaking(false)
    setAnalyser(null)
    if (!turn.has_audio) {ready(turn.id); return}
    const audio = new Audio('/api/turns/'+turn.id+'/question-audio?v='+turn.language)
    player.current = audio
    const context = playbackContext.current
    if (context?.state === 'running') {
      try {
        const meter = context.createAnalyser()
        meter.fftSize = 512
        const source = context.createMediaElementSource(audio)
        source.connect(meter)
        meter.connect(context.destination)
        playbackSource.current = source
        setAnalyser(meter)
      } catch {}
    }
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
      captureListening.current = false
      recorder.current?.stop().catch(() => {})
      setRecording(false)
      microphoneEnabled(false)
      playback.current = undefined
    } else if (!LIVE.includes(snap.state) || turn?.status !== 'READY') {
      captureListening.current = false
      recorder.current?.cancel()
      recorder.current = null
      microphoneEnabled(false)
      setRecording(false)
    }
    if (!LIVE.includes(snap.state) || turn?.status !== 'READY') {
      player.current?.pause()
      setReading(false)
      setSpeaking(false)
    }
    if (!['SETUP',...ACTIVE].includes(snap.state)) {
      micStream.current?.getTracks().forEach(track => track.stop())
      if (document.fullscreenElement) document.exitFullscreen().catch(() => {})
    }
  },[snap?.state,turn?.status])

  useEffect(() => {
    if (!network || !captureListening.current) return
    captureListening.current = false
    microphoneEnabled(false)
    recorder.current?.stop().catch(() => {})
    setRecording(false)
  },[network])

  useEffect(() => {
    setAnswer('')
    setEdited(null)
    setRecordStarted(null)
    setNotice('')
  },[turn?.id,turn?.recording_take])

  useEffect(() => {
    if (edited === null || !['READY','REVIEW'].includes(turn?.status)) return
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
    const fullscreen = document.fullscreenElement ? Promise.resolve() : document.documentElement.requestFullscreen()
    try {
      playbackContext.current ??= new AudioContext()
      playbackContext.current.resume().catch(() => {})
    } catch {}
    await fullscreen
    if (start && voice) {
      await openMicrophone()
      setMicError('')
    } else if (!start && live.current?.voice && !micStream.current?.getAudioTracks().some(track => track.readyState === 'live')) {
      captureBlocked.current = true
      setMuted(true)
      setMicError('Select Unmute microphone when you are ready to answer.')
    }
    const order = Date.now()
    const state = await api(path+(start ? '/start' : '/resume'),'POST',{
      fullscreen:!!document.fullscreenElement,voice,consent,devices:mic && speaker,liveInterview:true,
    })
    if (!start) {
      playback.current = undefined
      setNotice('Interview resumed. Any saved audio will stay with this answer.')
    }
    apply(state,order)
    if (state.turn?.status === 'READY') {
      playback.current = state.turn.id+'-'+state.turn.language
      play(state.turn)
    }
  }

  async function micTest() {
    const stream = await openMicrophone()
    const context = new AudioContext()
    try {
      microphoneEnabled(true)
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
    } finally {microphoneEnabled(false); await context.close()}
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
  voiceDraft.current = edited ?? turn?.answer_draft

  async function automaticFinish(current,question) {
    if (captureBlocked.current || recorder.current !== current || capturePending.current) return
    capturePending.current = true
    captureListening.current = false
    setRecording(false)
    microphoneEnabled(false)
    try {
      await current.stop()
      const editedAnswer = voiceDraft.current
      await api('/turns/'+question.id+'/finish','POST',{
        take:question.recording_take,...(editedAnswer == null ? {} : {answer:editedAnswer}),
      })
      if (recorder.current === current) recorder.current = null
    } catch (failure) {
      if (live.current?.turn?.id !== question.id || !ACTIVE.includes(live.current.state)) return
      captureBlocked.current = true
      setMuted(true)
      setMicError('Couldn’t send the answer yet. Unmute to retry from the saved audio.')
    } finally {
      capturePending.current = false
      refresh()
    }
  }

  async function startListening(question) {
    const path = '/turns/'+question.id
    capturePending.current = true
    try {
      const stream = await openMicrophone()
      if (recorder.current) {
        await api(path+'/recording/start','POST')
        await recorder.current.stop()
        recorder.current = null
      }
      const result = await api(path+'/recording/start','POST')
      let sequence = result.next_part
      const activity = new VoiceActivity({
        hasPriorSpeech: sequence > 0,
        onSpeech: () => {setRecordStarted(Date.now()); setRecording(true)},
        onSilence: () => automaticFinish(current,question),
      })
      const current = await Recorder.open(async bytes => {
        await api(path+'/audio-parts/'+sequence+'?take='+question.recording_take,'PUT',bytes,'audio/wav')
        sequence++
      },undefined,{stream,activity})
      const latest = live.current
      if (captureBlocked.current || !LIVE.includes(latest?.state) || latest.turn?.id !== question.id || latest.turn?.status !== 'READY') {
        current.cancel()
        return
      }
      recorder.current = current
      captureListening.current = true
      microphoneEnabled(true)
      if (sequence > 0) {
        setRecording(true)
        setRecordStarted(Date.now()-sequence*1000)
      }
      current.start()
    } catch (failure) {
      microphoneEnabled(false)
      captureBlocked.current = true
      setMuted(true)
      setMicError(failure.name === 'NotAllowedError'
        ? 'Microphone access was denied. Allow it in your browser and select Unmute microphone.'
        : 'Couldn’t listen. Check your microphone and select Unmute microphone.')
    } finally {capturePending.current = false}
  }

  useEffect(() => {
    if (!snap?.voice || !snap.running || !LIVE.includes(snap.state) || turn?.status !== 'READY' ||
        reading || muted || network || !document.fullscreenElement || capturePending.current || captureListening.current) return
    startListening(turn)
  },[snap?.state,snap?.running,turn?.id,turn?.status,reading,muted,network])

  async function toggleMute() {
    setMicError('')
    if (muted) {
      await openMicrophone()
      captureBlocked.current = false
      setMuted(false)
    } else {
      captureBlocked.current = true
      captureListening.current = false
      setMuted(true)
      microphoneEnabled(false)
      setRecording(false)
      if (recorder.current) {
        await recorder.current.stop()
        recorder.current = null
      }
      if (turn?.status === 'READY') await api(turnPath+'/recording/stop'+takeQuery,'POST')
      refresh()
    }
  }

  const remaining = snap ? snap.remaining_ms - (snap.running && !network ? Math.max(0,time-snap.received) : 0) : 0
  useEffect(() => {
    const deadlineLeft = snap?.live_interview ? snap.hard_remaining_ms - (time-snap.received) : remaining
    if (!snap?.voice || !snap.running || deadlineLeft > 0 || !recording || !recorder.current || capturePending.current) return
    automaticFinish(recorder.current,turn)
  },[remaining,recording,time])

  async function endViva(action) {
    microphoneEnabled(false)
    const order = Date.now()
    try {
      apply(await api(path+'/end','POST',{action}),order)
      setEndAction(null)
    } catch (failure) {
      if (captureListening.current && document.fullscreenElement) microphoneEnabled(true)
      throw failure
    }
  }

  const reviewing = turn?.status === 'REVIEW'
  const reviewingMs = Math.max(0,(turn?.review_ms || 0)-(snap ? time-snap.received : 0))
  const phase = snap?.state === 'PAUSED' || network ? 'paused' : speaking ? 'speaking' :
    reviewing ? 'reviewing' : ['TRANSCRIBE','GRADE','SCORED'].includes(turn?.status) ? 'processing' :
    ['QUESTION','TTS','TRANSLATE'].includes(turn?.status) ? 'generating' :
    LIVE.includes(snap?.state) && snap.running && turn?.status === 'READY' && snap.voice && !muted ? 'listening' : 'idle'
  const avatarState = phase === 'speaking' ? 'speaking' : phase === 'listening' ? 'listening' :
    ['processing','generating'].includes(phase) ? 'thinking' : 'idle'
  const statusLabel = {
    paused:'Interview paused',speaking:'Examiner speaking',reviewing:'Review your answer',
    processing:'Processing answer',generating:'Preparing next question',listening:recording ? 'Listening to your answer' : 'Listening',
    idle:muted ? 'Microphone muted' : 'Ready',
  }[phase]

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
      <section className="panel interview-stage" aria-label="AI examiner">
        <div className="interview-agent">
          <ExaminerAvatar state={avatarState} analyser={analyser} size={190}/>
          <p className="interview-state" role="status">{statusLabel}</p>
        </div>
        {turn?.question && <div className="interview-question">
          <p className="eyebrow">Question {turn.position}</p>
          <h2>{turn.question}</h2>
        </div>}
        {snap.stalled && <><Notice error>The examiner is temporarily unavailable. Your saved work is safe.</Notice>
          <button className="secondary" disabled={busy} onClick={() => task(async () => {
            await api(path+'/retry','POST'); refresh()
          })}>Retry examiner</button></>}
        {audioBlocked && <div className="actions">
          <button onClick={() => play(turn)}>Play question</button>
          <button onClick={() => ready(turn.id)}>Read question instead</button>
        </div>}
        {!audioBlocked && turn?.audio_fallback && <Notice>Question audio is unavailable. Read the question above.</Notice>}
      </section>
      <section className="panel interview-controls" aria-label="Your answer and interview controls">
        <div className="interview-toolbar">
          {snap.voice && <button type="button" className="secondary" disabled={busy || network || !LIVE.includes(snap.state)}
            onClick={() => task(toggleMute)}>{muted ? 'Unmute microphone' : 'Mute microphone'}</button>}
          {recording && <span className="recording-status is-active">Recording
            <span aria-label="Recording duration">{clock(time-(recordStarted ?? time))}</span></span>}
          {turn?.status === 'READY' && <Field label="Examiner language"><select value={turn.language}
            disabled={busy || recording || reading || !!turn.next_part || !snap.running}
            onChange={event => task(async () => {
              if (recorder.current) {
                microphoneEnabled(false)
                recorder.current.cancel()
                recorder.current = null
                captureListening.current = false
                await api(turnPath+'/recording/stop'+takeQuery,'POST')
              }
              await api(turnPath+'/language','POST',{language:event.target.value})
              refresh()
            })}>{Object.entries(LANGUAGES).map(([code,label]) => <option key={code} value={code}>{label}</option>)}</select></Field>}
        </div>
        <Notice error>{micError}</Notice>
        {snap.voice && (turn?.status === 'READY' || reviewing) && LIVE.includes(snap.state) && <>
          <Field label="Answer transcript"><textarea rows={3} maxLength={6000} value={finalText}
            placeholder="Your words will appear here as you speak."
            aria-describedby="transcription-mode" onChange={event => setEdited(event.target.value)}/></Field>
          <p className="muted" id="transcription-mode">{reviewing
            ? 'Correct any mistakes here. The next question starts automatically in '+clock(reviewingMs)+'.'
            : edited !== null || turn.answer_draft != null ? 'Your corrections are kept. New speech appears in the original transcript.'
            : 'Speak naturally. A short pause ends your answer.'}</p>
          {turn.recognition_unavailable && <Notice error>Speech recognition is unavailable. You can type corrections here. Your audio stays recorded.</Notice>}
          {transcript && <details className="voice-transcript"><summary>Original speech transcript</summary>
            <blockquote dir="auto">{transcript}</blockquote>
            <button type="button" className="text-button" onClick={() => setEdited(transcript)}>Copy original transcript</button>
          </details>}
          {reviewing && turn.has_answer_audio && <audio className="interview-playback" controls preload="metadata"
            aria-label="Replay this answer" src={'/api'+turnPath+'/answer-audio'}/>}
        </>}
        {!snap.voice && turn?.status === 'READY' && LIVE.includes(snap.state) && <>
          <Field label="Your answer"><textarea rows={4} maxLength={6000} value={answer}
            onChange={event => setAnswer(event.target.value)}/></Field>
          <button className="primary" disabled={busy || !snap.running || network || !answer.trim()}
            onClick={() => task(async () => {await api(turnPath+'/finish','POST',{answer}); refresh()})}>Send answer</button>
        </>}
        <div className="end-viva">
          {!endAction ? <button className="text-button" disabled={busy || network} onClick={() => setEndAction('give_up')}>Give up</button> :
            <div className="interview-confirm" role="group" aria-label="Confirm giving up">
              <h2>Give up on this interview?</h2>
              <p>Completed answers will be kept. Any answer you are still recording will be discarded.</p>
              <div className="actions">
                <button className="primary" disabled={busy || network} onClick={() => task(() => endViva('give_up'))}>Confirm giving up</button>
                <button className="text-button" disabled={busy} onClick={() => setEndAction(null)}>Keep going</button>
              </div>
            </div>}
        </div>
      </section>
    </>}
    {snap.state === 'AWAITING_END' && <section className="panel">
      <h2>{snap.reason === 'focus_limit' ? 'Interview closed' : 'Interview complete'}</h2>
      <p>{snap.reason === 'focus_limit' ? 'The focus limit was reached. End the interview to send your saved answers.'
        : 'End the interview when you are ready to send your saved answers for teacher review.'}</p>
      <button className="primary" disabled={busy || network} onClick={() => task(() => endViva('complete'))}>End interview</button>
    </section>}
    {!setup && !active && snap.state !== 'AWAITING_END' && <section className="panel">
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
