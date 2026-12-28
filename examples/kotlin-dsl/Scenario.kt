package bridge.example

import com.google.gson.Gson

private val gson = Gson()

data class Pos(val x: Int, val y: Int, val z: Int) {
    internal fun coordinates() = intArrayOf(x, y, z)
}

enum class Side { DOWN, UP, NORTH, SOUTH, WEST, EAST }

data class Block(
    val pos: Pos,
    val id: String? = null,
    val properties: Map<String, String> = emptyMap(),
    val blockEntityClass: String? = null
) {
    internal fun fields(): Map<String, Any?> {
        require(id != null || properties.isNotEmpty() || blockEntityClass != null)
        require(id == null || id.isNotBlank())
        require(blockEntityClass == null || blockEntityClass.isNotBlank())
        require(properties.all { (k, v) -> k.isNotBlank() && v.isNotBlank() })
        return mapOf("pos" to pos.coordinates(), "id" to id,
            "properties" to properties.takeIf { it.isNotEmpty() }?.toMap(),
            "blockEntityClass" to blockEntityClass)
    }
}

class Condition internal constructor(internal val fields: Map<String, Any?>)

fun blocksMatch(vararg blocks: Block): Condition {
    require(blocks.size in 1..64)
    return Condition(mapOf("check" to "blocks_match", "blocks" to blocks.map { it.fields() }))
}

fun itemsAtLeast(pos: Pos, item: String, count: Int, side: Side? = null): Condition {
    require(item.isNotBlank() && count > 0)
    return Condition(mapOf("check" to "item_count_min", "pos" to pos.coordinates(),
        "item" to item, "expected" to count, "side" to side?.name?.lowercase()))
}

@DslMarker
annotation class ScenarioDsl

@ScenarioDsl
class Steps internal constructor() {
    private val steps = mutableListOf<Map<String, Any?>>()
    private val cleanup = mutableListOf<Map<String, Any?>>()
    private val snapshots = mutableSetOf<String>()

    internal fun build(): List<Map<String, Any?>> {
        require(steps.isNotEmpty()) { "An empty scenario cannot verify anything" }
        return steps + cleanup
    }

    fun expect(condition: Condition) {
        steps += mapOf("type" to "assert") + condition.fields
    }

    fun await(condition: Condition, timeoutTicks: Int = 100, intervalTicks: Int = 1) {
        require(timeoutTicks in 1..6000 && intervalTicks in 1..6000)
        steps += mapOf("type" to "wait_until", "timeoutTicks" to timeoutTicks,
            "intervalTicks" to intervalTicks) + condition.fields
    }

    fun snapshot(name: String, pos: Pos) {
        require(name.isNotBlank() && snapshots.add(name)) { "Blank or duplicate snapshot name" }
        steps += mapOf("type" to "snapshot", "name" to name, "pos" to pos.coordinates())
    }

    fun expectChange(before: String, after: String, changed: Boolean = true) {
        require(before in snapshots && after in snapshots) { "Take both snapshots before comparing them" }
        steps += mapOf("type" to "assert", "check" to "diff_changed",
            "before" to before, "after" to after, "expected" to changed)
    }

    fun place(pos: Pos, state: String) {
        require(state.isNotBlank())
        steps += mapOf("type" to "set_blocks", "requireLoaded" to true,
            "blocks" to listOf(mapOf("pos" to pos.coordinates(), "state" to state)))
    }

    private fun mutate(pos: Pos, side: Side?, kind: String, op: String, payload: Map<String, Any?>) {
        steps += mapOf("type" to "cap_mutate", "pos" to pos.coordinates(),
            "kind" to kind, "op" to op, "side" to side?.name?.lowercase(), "payload" to payload)
    }

    fun insert(pos: Pos, item: String, count: Int, slot: Int? = null, side: Side? = null) {
        require(item.isNotBlank() && count > 0 && (slot == null || slot >= 0))
        mutate(pos, side, "item", "insert",
            mapOf("item" to mapOf("id" to item, "count" to count), "slot" to slot))
    }

    fun extract(pos: Pos, slot: Int, amount: Int, side: Side? = null) {
        require(slot >= 0 && amount > 0)
        mutate(pos, side, "item", "extract", mapOf("slot" to slot, "amount" to amount))
    }

    fun receiveEnergy(pos: Pos, amount: Int, side: Side? = null) {
        require(amount > 0)
        mutate(pos, side, "energy", "receive", mapOf("amount" to amount))
    }

    fun fillTank(pos: Pos, fluid: String, amount: Int, side: Side? = null) {
        require(fluid.isNotBlank() && amount > 0)
        mutate(pos, side, "fluid", "fill", mapOf("fluid" to mapOf("id" to fluid, "amount" to amount)))
    }

    // The server still enforces its deadline. These are explicit actions, not a world rollback.
    fun cleanup(block: Steps.() -> Unit) {
        cleanup += Steps().apply(block).build().map { it + ("always" to true) }
    }
}

fun scenario(name: String, dimension: String = "minecraft:overworld",
             failuresOnly: Boolean = true, failFast: Boolean = true,
             block: Steps.() -> Unit): String {
    require(name.isNotBlank() && dimension.isNotBlank())
    return gson.toJson(mapOf("name" to name, "dimension" to dimension,
        "report" to if (failuresOnly) "failures" else "full",
        "failFast" to failFast, "steps" to Steps().apply(block).build()))
}
