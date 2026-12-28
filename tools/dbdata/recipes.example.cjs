// Only used when explicitly passed to dbdata.cjs. Edit this file before generating your plan.
ServerEvents.recipes(event => {
  event.remove({ id: 'minecraft:torch' })
  event.shaped('6x minecraft:torch', ['C', 'S'], {
    C: 'minecraft:coal',
    S: '#c:rods/wooden'
  }).id('minecraft:torch')

  event.replaceInput({ id: 'minecraft:ladder' }, 'minecraft:stick', '#c:rods/wooden')
  for (const input of ['granite', 'andesite']) {
    event.smelting('minecraft:stone', 'minecraft:' + input)
      .xp(0.1).cookingTime(100).id('packtest:stone_from_' + input)
  }
})
