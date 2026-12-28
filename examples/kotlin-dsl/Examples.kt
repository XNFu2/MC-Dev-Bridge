package bridge.example

private val origin = Pos(0, 70, 0)

fun observe() = scenario("Observe two air blocks") {
    await(blocksMatch(
        Block(origin, "minecraft:air"),
        Block(Pos(1, 70, 0), "minecraft:air")
    ), timeoutTicks = 40, intervalTicks = 2)
    snapshot("before", origin)
    expect(blocksMatch(Block(origin, "minecraft:air")))
    snapshot("after", origin)
    expectChange("before", "after", changed = false)
}

// Only for a dedicated, disposable test pad. The cleanup also runs after failed assertions.
fun barrel() = scenario("Barrel inventory", failuresOnly = false) {
    place(origin, "minecraft:barrel[facing=north]")
    await(blocksMatch(Block(origin, "minecraft:barrel", mapOf("facing" to "north"))))
    snapshot("empty", origin)
    insert(origin, "minecraft:iron_ingot", count = 3, slot = 0)
    await(itemsAtLeast(origin, "minecraft:iron_ingot", 3))
    snapshot("filled", origin)
    expectChange("empty", "filled")
    cleanup {
        extract(origin, slot = 0, amount = 3)
        place(origin, "minecraft:air")
    }
}
