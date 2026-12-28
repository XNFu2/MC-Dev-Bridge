package bridge.example

import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path

private fun rejects(block: Steps.() -> Unit) {
    check(runCatching { scenario("invalid", block = block) }.exceptionOrNull() is IllegalArgumentException)
}

fun main(args: Array<String>) {
    val observeJson = observe()
    val barrelJson = barrel()
    val inspect = JsonParser.parseString(observeJson).asJsonObject
    check(inspect["report"].asString == "failures" && inspect["failFast"].asBoolean)
    val readSteps = inspect["steps"].asJsonArray.map { it.asJsonObject }
    check(readSteps.map { it["type"].asString } ==
        listOf("wait_until", "snapshot", "assert", "snapshot", "assert"))
    val wait = readSteps.first()
    check(wait["check"].asString == "blocks_match" && wait["intervalTicks"].asInt == 2)
    val blocks = wait["blocks"].asJsonArray
    check(blocks.size() == 2 && blocks[1].asJsonObject["pos"].toString() == "[1,70,0]")
    check(!blocks[0].asJsonObject.has("properties") && !readSteps.last()["expected"].asBoolean)

    val barrel = JsonParser.parseString(barrelJson).asJsonObject
    check(barrel["report"].asString == "full")
    val steps = barrel["steps"].asJsonArray.map { it.asJsonObject }
    check(steps.size == 9 && steps.takeLast(2).all { it["always"].asBoolean })
    check(steps.take(7).none { it.has("always") })
    check(!steps[3].has("side") && steps[3]["op"].asString == "insert")
    check(steps[3]["payload"].asJsonObject["item"].asJsonObject["count"].asInt == 3)
    check(steps[4]["check"].asString == "item_count_min" && steps[4]["expected"].asInt == 3)

    val p = Pos(0, 70, 0)
    val extra = scenario("Generic capabilities") {
        receiveEnergy(p, 1000, Side.UP)
        fillTank(p, "minecraft:water", 250)
    }
    val caps = JsonParser.parseString(extra).asJsonObject["steps"].asJsonArray
    check(caps[0].asJsonObject["side"].asString == "up")
    check(caps[1].asJsonObject["payload"].asJsonObject["fluid"].asJsonObject["amount"].asInt == 250)

    rejects { }
    rejects { expect(blocksMatch(Block(p))) }
    rejects { expect(blocksMatch(*Array(65) { Block(p, "minecraft:air") })) }
    rejects { await(itemsAtLeast(p, "minecraft:stone", 1), timeoutTicks = 0) }
    rejects { insert(p, "minecraft:stone", 0) }
    rejects { snapshot("a", p); snapshot("a", p) }
    rejects { expectChange("a", "b") }

    val output = Files.createDirectories(Path.of(args.single()))
    Files.writeString(output.resolve("observe.json"), observeJson)
    Files.writeString(output.resolve("barrel.json"), barrelJson)
    println("Kotlin DSL checks passed. Generated observe.json and barrel.json under $output")
}
