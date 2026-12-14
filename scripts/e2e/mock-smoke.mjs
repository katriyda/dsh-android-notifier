#!/usr/bin/env node

import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { fileURLToPath } from 'node:url'

const script = fileURLToPath(new URL('./mock-plugin.mjs', import.meta.url))
const port = 30000 + Math.floor(Math.random() * 20000)
const base = 'http://127.0.0.1:' + port

const child = spawn(process.execPath, [script], {
  env: { ...process.env, PORT: String(port) },
  stdio: ['ignore', 'pipe', 'pipe'],
})

const failures = []
let exited = false

child.on('exit', () => {
  exited = true
})

function check(name, condition, detail = '') {
  if (condition) {
    console.log('ok   ' + name)
    return
  }
  failures.push(name + (detail === '' ? '' : ' (' + detail + ')'))
  console.log('FAIL ' + name + ' ' + detail)
}

async function waitReady() {
  for (let attempt = 0; attempt < 60; attempt += 1) {
    try {
      const response = await fetch(base + '/_mock/state')
      if (response.ok) return
    } catch {
    }
    await new Promise(resolve => setTimeout(resolve, 100))
  }
  throw new Error('mock server did not start')
}

async function post(path, body) {
  const response = await fetch(base + path, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify(body ?? {}),
  })
  return response.json()
}

async function state() {
  return (await fetch(base + '/_dsh-notify/state')).json()
}

async function readStream(frames, version) {
  const response = await fetch(base + '/_dsh-notify/stream?since=0&v=' + version)
  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  while (frames.length < 12) {
    const chunk = await reader.read()
    if (chunk.done) break
    buffer += decoder.decode(chunk.value, { stream: true })
    const blocks = buffer.split('\n\n')
    buffer = blocks.pop() ?? ''
    for (const block of blocks) {
      const line = block.split('\n').find(entry => entry.startsWith('data: '))
      if (line !== undefined) frames.push(JSON.parse(line.slice(6)))
    }
  }
  await reader.cancel()
}

async function main() {
  await waitReady()

  await post('/_mock/reset')
  const streamFrames = []
  readStream(streamFrames, 3).catch(() => {})
  await new Promise(resolve => setTimeout(resolve, 150))

  await post('/_mock/event', { type: 'run', session: 's1', title: '修复登录白屏' })
  await post('/_mock/event', { type: 'wait', session: 's1', interaction: 'APPROVAL', summary: '允许执行 git push', ageMs: 720000 })
  let snapshot = await state()
  const waiting = snapshot.sessions.find(entry => entry.id === 's1')
  check('waiting approval has the interaction facts', waiting.interaction === 'APPROVAL' && waiting.summary === '允许执行 git push')
  check('waiting age comes from the server', waiting.ageMs >= 719000, String(waiting.ageMs))
  check('waiting session gets a legacy phase for old apps', waiting.legacyPhase === 'AWAITING')

  await post('/_mock/event', { type: 'answer', session: 's1' })
  snapshot = await state()
  check('an answer returns the session to running', snapshot.sessions[0].interaction === 'NONE' && snapshot.sessions[0].turn === 'OPEN')

  await post('/_mock/event', { type: 'job', session: 's2', title: '构建 APK', count: 2, label: 'npm run build' })
  await post('/_mock/event', { type: 'end', session: 's2', outcome: 'COMPLETED' })
  snapshot = await state()
  const background = snapshot.sessions.find(entry => entry.id === 's2')
  check('a background job keeps a finished turn continuing', background.turn === 'CONTINUING' && background.jobs.running === 2)

  await post('/_mock/event', { type: 'end', session: 's3', outcome: 'ERROR', message: '磁盘已满', title: '导入数据' })
  snapshot = await state()
  const failed = snapshot.sessions.find(entry => entry.id === 's3')
  check('an error outcome is carried with its message', failed.outcome.kind === 'ERROR' && failed.outcome.message === '磁盘已满')

  await post('/_mock/event', { type: 'wait', session: 'child', duration: 0, summary: '子任务' })
  await post('/_mock/event', { type: 'children', session: 'p1', running: 1, awaiting: 1, title: '父会话' })
  snapshot = await state()
  const parent = snapshot.sessions.find(entry => entry.id === 'p1')
  check('children counts reach the parent projection', parent.children.awaiting === 1 && parent.activity === 'CHILDREN')

  await post('/_mock/event', { type: 'dispose', session: 'child' })
  snapshot = await state()
  check('a disposed session leaves the snapshot', snapshot.sessions.every(entry => entry.id !== 'child'))

  await post('/_mock/gap?drop=40')
  const poll = (await fetch(base + '/_dsh-notify/poll?since=1&v=3')).json ? await (await fetch(base + '/_dsh-notify/poll?since=1&v=3')).json() : null
  check('a poll asks for reconciliation after a gap', poll.gap === true)

  await post('/_mock/mode?complete=false')
  snapshot = await state()
  check('an incomplete snapshot is reported', snapshot.complete === false)
  await post('/_mock/mode?complete=true')

  await post('/_mock/restart?keep=1')
  snapshot = await state()
  check('a restart changes the generation', snapshot.bootId.startsWith('b-') && snapshot.streamSeq === 0)
  check('a restart keeps sessions when asked', snapshot.sessions.length > 0)

  check('the stream delivered state frames', streamFrames.some(frame => frame.type === 'ready') && streamFrames.some(frame => frame.session?.id === 's1'), String(streamFrames.length))

  const legacy404 = (await fetch(base + '/_dsh-notify/state')).status
  check('state is served on the v3 mock', legacy404 === 200)

  if (failures.length > 0) {
    console.log('\n' + failures.length + ' check(s) failed')
    process.exitCode = 1
    return
  }
  console.log('\nall mock checks passed')
}

main()
  .catch(error => {
    console.error(error)
    process.exitCode = 1
  })
  .finally(() => {
    if (!exited) child.kill()
  })
