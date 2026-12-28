package com.xnfu.mc_dev_bridge.datasync;

import static com.xnfu.mc_dev_bridge.datasync.DataJson.*;

import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.security.SafeGamePaths;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;

final class Workspace {
    private final JsonObject batch = new JsonObject();
    private final JsonObject data = new JsonObject();
    private int budget = LIMIT;
    private int entries;

    byte[] collect(Path game) throws IOException {
        var root = SafeGamePaths.resolveSafeGameSubdir(game, "mc_dev_bridge/overrides");
        require(Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS), "请先创建 mc_dev_bridge/overrides 并放入数据");
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                require(!attrs.isOther() && !attrs.isSymbolicLink() && ++entries <= 1024
                        && root.relativize(dir).getNameCount() <= 20, "工作区目录不安全或超限");
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                require(attrs.isRegularFile() && !attrs.isOther() && !attrs.isSymbolicLink()
                        && ++entries <= 1024 && attrs.size() <= budget, "工作区只支持有界普通文件");
                String name = root.relativize(file).toString().replace('\\', '/');
                Path safe = SafeGamePaths.resolveSafeChildFile(root, name);
                try (var input = Files.newInputStream(safe, LinkOption.NOFOLLOW_LINKS)) {
                    byte[] raw = input.readNBytes(budget + 1);
                    var value = parse(raw, budget);
                    budget -= raw.length;
                    if (name.equals("recipes.json")) batch.add("recipes", value);
                    else if (name.equals("drop.json")) batch.add("drop", value);
                    else {
                        require(name.startsWith("data/") && name.endsWith(".json"), "工作区含不支持的文件 " + name);
                        String key = name.substring(5, name.length() - 5).replaceFirst("/", ":");
                        DataRules.Key.parse(key);
                        require(!data.has(key), "资源 ID 重复");
                        data.add(key, value);
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
        if (!data.isEmpty()) batch.add("data", data);
        require(!batch.isEmpty(), "工作区为空");
        byte[] payload = bytes(batch);
        require(payload.length <= LIMIT, "本次上传超过 384 KiB");
        return payload;
    }
}
