package com.xnfu.mc_dev_bridge.tool.l2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.xnfu.mc_dev_bridge.security.SafeGamePaths;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StructureFilesTest {
    @TempDir Path game;

    @Test
    void resolutionIsSideEffectFreeAndSupportsNestedPaths() {
        Path base = SafeGamePaths.resolveSafeGameSubdir(game, "./mc_dev_bridge/structures");
        Path target = SafeGamePaths.resolveSafeChildFile(base, "测试\\winter camp/tower.nbt");
        assertEquals(game.resolve("mc_dev_bridge/structures/测试/winter camp/tower.nbt"), target);
        assertFalse(Files.exists(base));
        assertThrows(IllegalArgumentException.class, () -> SafeGamePaths.resolveSafeGameSubdir(game, "."));
        assertThrows(IllegalArgumentException.class, () -> SafeGamePaths.resolveSafeChildFile(base, target.toString()));
    }

    @Test
    void compressedRoundTripAndReplacement() throws IOException {
        Path target = game.resolve("structures/village/tower.nbt");
        assertEquals("NOT_FOUND", assertThrows(BridgeException.class,
                () -> StructurePlaceTool.readStructure(target)).getCode());
        CompoundTag tag = new CompoundTag();
        for (int version = 1; version <= 2; version++) {
            tag.putInt("version", version);
            SafeGamePaths.writeAtomically(game, target, output -> NbtIo.writeCompressed(tag, output), () -> {});
            assertEquals(tag, StructurePlaceTool.readStructure(target));
        }
    }

    @Test
    void oversizedStructureIsRejectedBeforeDecoding() throws IOException {
        Path target = game.resolve("large.nbt");
        try (var file = FileChannel.open(target, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW)) {
            file.position(16L * 1024 * 1024).write(ByteBuffer.wrap(new byte[1]));
        }
        BridgeException error = assertThrows(BridgeException.class, () -> StructurePlaceTool.readStructure(target));
        assertEquals("INVALID_ARGUMENT", error.getCode());
        assertEquals("Compressed structure exceeds 16 MiB.", error.getMessage());
    }

    @Test
    void failedOrCancelledCapturePreservesOldFileAndCleansUp() throws IOException {
        Path target = Files.writeString(game.resolve("view.png"), "original");
        assertThrows(IOException.class, () -> SafeGamePaths.writeAtomically(game, target, output -> {
            output.write(1);
            throw new IOException("encoding failed");
        }, () -> {}));
        assertThrows(BridgeException.class, () -> SafeGamePaths.writeAtomically(game, target,
                output -> output.write(2), () -> { throw BridgeException.timeout("expired"); }));
        assertEquals("original", Files.readString(target));
        try (var files = Files.list(game)) {
            assertEquals(1, files.count());
        }
    }

    @Test
    void outputRequiresAnOrdinaryPngOrNbtFile() throws IOException {
        Path folder = Files.createDirectory(game.resolve("folder.png"));
        assertThrows(IllegalArgumentException.class, () -> SafeGamePaths.writeAtomically(game,
                folder, output -> output.write(1), () -> {}));
        assertThrows(IllegalArgumentException.class, () -> SafeGamePaths.writeAtomically(game,
                game.resolve("view.txt"), output -> output.write(1), () -> {}));
    }

    @Test
    void captureCountsBothCornersAndChecksVolumeBeforeAllocating() {
        assertEquals(new Vec3i(64, 64, 64), StructureGrabTool.checkedSize(new BlockPos(63, 63, 63), BlockPos.ZERO));
        assertThrows(BridgeException.class, () -> StructureGrabTool.checkedSize(BlockPos.ZERO, new BlockPos(63, 64, 63)));
    }
}
