import React, {useState} from 'react'

// The first five entries keep the hues of older cards close to their original colors.
const mochaColors = [
  ['Green', '#a6e3a1'],
  ['Blue', '#89b4fa'],
  ['Peach', '#fab387'],
  ['Yellow', '#f9e2af'],
  ['Lavender', '#b4befe'],
  ['Rosewater', '#f5e0dc'],
  ['Flamingo', '#f2cdcd'],
  ['Pink', '#f5c2e7'],
  ['Mauve', '#cba6f7'],
  ['Red', '#f38ba8'],
  ['Maroon', '#eba0ac'],
  ['Teal', '#94e2d5'],
  ['Sky', '#89dceb'],
  ['Sapphire', '#74c7ec'],
]

export function classColorStyle(color) {
  return {'--card-color': (mochaColors[color] ?? mochaColors[0])[1]}
}

export function ClassColorPicker({initial = 0, previewTitle}) {
  const [selected,setSelected] = useState(initial)
  return <>
    {previewTitle && <div className="class-banner class-color-preview" style={classColorStyle(selected)}>
      <span aria-hidden="true" className="banner-print"/>
      <strong>{previewTitle}</strong>
    </div>}
    <fieldset className="class-color-picker">
      <legend>Card color · Catppuccin Mocha</legend>
      <div className="class-swatches">{mochaColors.map(([name],index) => <label key={name}>
        <input type="radio" name="color" value={index} checked={selected === index} onChange={() => setSelected(index)}/>
        <span className="class-swatch" style={classColorStyle(index)}>{name}</span>
      </label>)}</div>
    </fieldset>
  </>
}
