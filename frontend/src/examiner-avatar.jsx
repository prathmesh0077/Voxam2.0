import React from 'react'

export function ExaminerAvatar({speaking}) {
  return <div className={'examiner-avatar'+(speaking ? ' is-speaking' : '')} aria-hidden="true">
    <svg viewBox="0 0 112 112" focusable="false">
      <circle cx="56" cy="57" r="49" className="robot-halo"/>
      <path d="M56 28V18" className="robot-outline" fill="none"/>
      <circle cx="56" cy="15" r="4" className="robot-signal"/>
      <rect x="16" y="44" width="13" height="24" rx="6" className="robot-ear"/>
      <rect x="83" y="44" width="13" height="24" rx="6" className="robot-ear"/>
      <rect x="24" y="27" width="64" height="59" rx="20" className="robot-shell"/>
      <rect x="32" y="38" width="48" height="38" rx="13" className="robot-screen"/>
      <g className="robot-eyes">
        <rect x="41" y="48" width="6" height="11" rx="3"/>
        <rect x="65" y="48" width="6" height="11" rx="3"/>
      </g>
      <circle cx="39" cy="64" r="2" className="robot-signal"/>
      <circle cx="73" cy="64" r="2" className="robot-signal"/>
      <path d="M51 65q5 5 10 0" className="robot-smile" fill="none"/>
      <ellipse cx="56" cy="67" rx="6" ry="4" className="robot-mouth"/>
      <path d="M47 86v6h18v-6" className="robot-outline" fill="none"/>
    </svg>
  </div>
}
