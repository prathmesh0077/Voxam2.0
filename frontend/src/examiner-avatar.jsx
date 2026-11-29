import React, {useEffect, useId, useRef} from 'react'

export function ExaminerAvatar({state = 'idle', analyser, size = 160}) {
  const gradient = useId()
  const mouth = useRef(null)
  useEffect(() => {
    if (state !== 'speaking' || !analyser || matchMedia('(prefers-reduced-motion: reduce)').matches) return
    let frame
    let level = 0
    const waveform = new Float32Array(analyser.fftSize)
    const frequency = new Uint8Array(analyser.frequencyBinCount)
    function animate() {
      analyser.getFloatTimeDomainData(waveform)
      analyser.getByteFrequencyData(frequency)
      const volume = Math.sqrt(waveform.reduce((sum,value) => sum+value*value,0)/waveform.length)
      level += (Math.min(1,volume*8)-level)*.37
      const low = frequency.subarray(2,12).reduce((sum,value) => sum+value,0)/10
      const mid = frequency.subarray(12,36).reduce((sum,value) => sum+value,0)/24
      mouth.current?.style.setProperty('--mouth-y',.16+level*1.16)
      mouth.current?.style.setProperty('--mouth-x',1+level*(mid > low ? .27 : -.23))
      frame = requestAnimationFrame(animate)
    }
    frame = requestAnimationFrame(animate)
    return () => {
      cancelAnimationFrame(frame)
      mouth.current?.style.removeProperty('--mouth-y')
      mouth.current?.style.removeProperty('--mouth-x')
    }
  },[state,analyser])

  return <svg className="voice-agent" data-state={state} data-analyser={!!analyser} width={size} height={size}
    viewBox="0 0 112 112" focusable="false" aria-hidden="true">
    <defs>
      <linearGradient id={gradient} x1="0" x2="0" y1="0" y2="1">
        <stop stopColor="#b1a0fb"/><stop offset=".55" stopColor="#7c9cf4"/><stop offset="1" stopColor="#4b45ee"/>
      </linearGradient>
    </defs>
    <path className="agent-cloud" fill={'url(#'+gradient+')'}
      d="M57 7c8 0 15 3 21 8 9-2 18 2 23 9 5 7 7 15 5 23 6 7 8 16 5 24-3 9-10 15-19 18-2 8-8 15-16 18-9 4-20 2-27-5-9 2-18 0-25-6-7-5-10-15-8-23-8-7-12-16-10-25 1-10 8-18 18-22C30 13 43 6 57 7Z"
      transform="translate(4 3) scale(.92)"/>
    <g className="agent-gaze" fill="#fff">
      <g className="agent-eyes">
        <ellipse cx="44" cy="50" rx="4.5" ry="7"/>
        <ellipse cx="68" cy="50" rx="4.5" ry="7"/>
      </g>
    </g>
    <ellipse ref={mouth} className="agent-mouth" fill="#fff" cx="56" cy="66" rx="10" ry="7"/>
  </svg>
}
