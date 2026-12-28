// priority: -99999
// Server-owned adapter. Only install alongside mc_dev_bridge_data on the dedicated server.
const MCDBData = Java.loadClass('com.xnfu.mc_dev_bridge.datasync.RecipeBridge')

ServerEvents.generateData('last', event => {
  const data = JSON.parse(MCDBData.dataJson())
  Object.keys(data).forEach(key => event.json(key, data[key]))
  MCDBData.dataApplied()
})

ServerEvents.recipes(event => {
  const ops = JSON.parse(MCDBData.recipesJson())
  let matches = 0
  ops.forEach(o => {
    if (o.filter) {
      let ids = event.findRecipeIds(o.filter)
      matches += ids.size()
      if (matches > 1024) throw new Error('MCDB match budget exceeded')
      ids.forEach(id => MCDBData.recordMatch(String(id), o.op === 'remove'))
    }
    let recipe
    switch (o.op) {
      case 'remove': event.remove(o.filter); return
      case 'replaceInput': event.replaceInput(o.filter, o.from, o.to); return
      case 'replaceOutput': event.replaceOutput(o.filter, o.from, o.to); return
      case 'shaped': recipe = event.shaped(o.output, o.pattern, o.key); break
      case 'shapeless': recipe = event.shapeless(o.output, o.ingredients); break
      case 'smelting': recipe = event.smelting(o.output, o.input); break
      case 'blasting': recipe = event.blasting(o.output, o.input); break
      case 'smoking': recipe = event.smoking(o.output, o.input); break
      case 'campfireCooking': recipe = event.campfireCooking(o.output, o.input); break
      case 'stonecutting': recipe = event.stonecutting(o.output, o.input); break
      case 'custom': recipe = event.custom(o.recipe); break
      default: throw new Error('MCDB unknown operation')
    }
    if (o.xp !== undefined) recipe.xp(o.xp)
    if (o.cookingTime !== undefined) recipe.cookingTime(o.cookingTime)
    recipe.id(o.id)
  })
  MCDBData.recipesApplied()
})
