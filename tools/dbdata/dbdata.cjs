#!/usr/bin/env node
// Explicit local build step. Run only trusted local JavaScript. No server connection.
'use strict'
const fs = require('node:fs')
const path = require('node:path')
const [source, gameDir = process.cwd()] = process.argv.slice(2)
if (!source) throw new Error('node dbdata.cjs recipes.example.cjs [Minecraft game directory]')
const ops = []
function add(op) {
  ops.push(op)
  return {
    id(value) { op.id = value; return this },
    xp(value) { op.xp = value; return this },
    cookingTime(value) { op.cookingTime = value; return this }
  }
}
const event = {
  shaped: (output, pattern, key) => add({ op: 'shaped', output, pattern, key }),
  shapeless: (output, ingredients) => add({ op: 'shapeless', output, ingredients }),
  custom: recipe => add({ op: 'custom', recipe }),
  remove: filter => { ops.push({ op: 'remove', filter }) },
  replaceInput: (filter, from, to) => { ops.push({ op: 'replaceInput', filter, from, to }) },
  replaceOutput: (filter, from, to) => { ops.push({ op: 'replaceOutput', filter, from, to }) }
}
for (const op of ['smelting', 'blasting', 'smoking', 'campfireCooking', 'stonecutting']) {
  event[op] = (output, input) => add({ op, output, input })
}
global.ServerEvents = { recipes: fn => fn(event) }
require(path.resolve(source))
if (!ops.length || ops.length > 256) throw new Error('Expected 1 to 256 operations')
for (const op of ops) {
  if (!op.filter && !op.id) throw new Error('Add .id("namespace:path") to ' + op.op)
}
const file = path.resolve(gameDir, 'mc_dev_bridge', 'overrides', 'recipes.json')
const contents = JSON.stringify(ops, null, 2) + '\n'
if (Buffer.byteLength(contents) > 384 * 1024) throw new Error('Plan exceeds 384 KiB')
fs.mkdirSync(path.dirname(file), { recursive: true })
fs.writeFileSync(file + '.tmp', contents, { flag: 'wx' })
fs.renameSync(file + '.tmp', file)
console.log('Generated ' + ops.length + ' operations at ' + file)
