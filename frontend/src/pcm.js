import workletUrl from './recorder-worklet.js?url&no-inline'

export function wav(samples) {
  const bytes = new ArrayBuffer(44 + samples.length * 2)
  const view = new DataView(bytes)
  const ascii = (offset, text) => [...text].forEach((char,i) => view.setUint8(offset+i,char.charCodeAt(0)))
  ascii(0,'RIFF'); view.setUint32(4,bytes.byteLength-8,true); ascii(8,'WAVE')
  ascii(12,'fmt '); view.setUint32(16,16,true); view.setUint16(20,1,true); view.setUint16(22,1,true)
  view.setUint32(24,16000,true); view.setUint32(28,32000,true); view.setUint16(32,2,true)
  view.setUint16(34,16,true); ascii(36,'data'); view.setUint32(40,bytes.byteLength-44,true)
  for (let i=0;i<samples.length;i++) {
    const sample = Math.max(-1,Math.min(1,samples[i]))
    view.setInt16(44+i*2,sample < 0 ? sample*32768 : sample*32767,true)
  }
  return bytes
}

export class Recorder {
  static async open(upload,onInterrupted) {
    const stream = await navigator.mediaDevices.getUserMedia({audio:{channelCount:1},video:false})
    const context = new AudioContext({sampleRate:16000})
    try {
      await context.audioWorklet.addModule(workletUrl)
      const node = new AudioWorkletNode(context,'voxam-pcm')
      const source = context.createMediaStreamSource(stream)
      const silent = context.createGain()
      silent.gain.value = 0
      node.connect(silent).connect(context.destination)
      const recorder = new Recorder(stream,context,source,node,upload)
      for (const track of stream.getAudioTracks()) track.addEventListener('ended', () => onInterrupted?.())
      await context.resume()
      return recorder
    } catch (error) {
      stream.getTracks().forEach(track => track.stop())
      await context.close()
      throw error
    }
  }

  constructor(stream,context,source,node,upload) {
    this.stream = stream
    this.context = context
    this.source = source
    this.node = node
    this.upload = upload
    this.queue = []
    node.port.onmessage = ({data}) => {
      if (data.samples?.length) {
        this.queue.push(wav(data.samples))
        this.drain().catch(() => {})
      }
      if (data.flushed) this.resolveFlush?.()
    }
  }

  start() {this.source.connect(this.node)}

  async drain() {
    if (this.sending) return this.sending
    this.sending = (async () => {
      while (this.queue.length) {
        await this.upload(this.queue[0])
        this.queue.shift()
      }
    })()
    try {await this.sending}
    finally {this.sending = null}
  }

  async stop() {
    this.stopping ??= this.closeMicrophone()
    await this.stopping
    await this.drain()
  }

  async closeMicrophone() {
    if (this.context.state !== 'closed') {
      try {
        this.source.disconnect()
        await new Promise(resolve => {
          const timeout = setTimeout(resolve,400)
          this.resolveFlush = () => {clearTimeout(timeout); resolve()}
          this.node.port.postMessage('flush')
        })
      } finally {
        this.stream.getTracks().forEach(track => track.stop())
        await this.context.close()
      }
    }
  }

  cancel() {
    this.stream.getTracks().forEach(track => track.stop())
    this.node.port.onmessage = null
    this.queue = []
    if (this.context.state !== 'closed') this.context.close().catch(() => {})
  }
}
