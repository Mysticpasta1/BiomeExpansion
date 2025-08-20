package com.mystic.biomeexpansion;

import com.mojang.logging.LogUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.event.level.BlockEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.config.ModConfigEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.tags.ITagManager;
import org.slf4j.Logger;

import java.util.*;

@Mod(BiomeExpansion.MODID)
public class BiomeExpansion {
    public static final String MODID = "biomeexpansion";
    private static final Logger LOGGER = LogUtils.getLogger();

    public BiomeExpansion(FMLJavaModLoadingContext context) {
        context.registerConfig(ModConfig.Type.COMMON, Config.SPEC);
    }

    public static final class Config {
        private static final ForgeConfigSpec.Builder B = new ForgeConfigSpec.Builder();

        public static final ForgeConfigSpec.IntValue MAX_CHUNKS_TO_CONVERT =
                B.comment("Maximum number of chunks a single placement can convert (flood-fill).")
                        .defineInRange("maxChunksToConvert", 2048, 1, 1_000_000);

        public static final ForgeConfigSpec.BooleanValue FORCE_WHOLE_CHUNKS_AT_BORDER =
                B.comment("If true, overwrite entire touched chunks (including rivers/shores).",
                                "If false, only replace biome cells that match the original biome.")
                        .define("forceWholeChunksAtBorder", false);

        public static final ForgeConfigSpec.ConfigValue<List<? extends String>> MAPPINGS =
                B.comment("Block-to-biome mappings. One per line: <selector>=<biome_id>",
                                "Selectors:",
                                "  - Exact block id (namespace:path)",
                                "  - Block tag starting with '#', e.g. #forge:ores",
                                "  - '*' wildcard default",
                                "Examples:",
                                "  minecraft:oak_log=minecraft:forest",
                                "  #forge:ores=biomesoplenty:origin_valley",
                                "  *=minecraft:plains")
                        .defineList("mappings",
                                List.of(
                                        "minecraft:oak_sapling=minecraft:plains",
                                        "#forge:stone=minecraft:windswept_hills",
                                        "*=minecraft:forest"
                                ),
                                o -> o instanceof String);

        public static final ForgeConfigSpec SPEC = B.build();

        // Parsed caches
        private static volatile Map<ResourceLocation, ResourceLocation> EXACT = Map.of(); // blockId -> biomeId
        private static volatile Map<ResourceLocation, ResourceLocation> TAGS  = Map.of(); // tagId   -> biomeId
        private static volatile ResourceLocation WILDCARD = null;                          // default biome

        static void parse() {
            List<? extends String> list = MAPPINGS.get();
            Map<ResourceLocation, ResourceLocation> exact = new HashMap<>();
            Map<ResourceLocation, ResourceLocation> tags  = new HashMap<>();
            ResourceLocation wildcard = null;

            for (String raw : list) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("# ") || line.startsWith("//")) continue;

                int eq = line.indexOf('=');
                if (eq <= 0 || eq >= line.length() - 1) {
                    LOGGER.warn("[{}] Bad mapping '{}', expected '<selector>=<biome>'", MODID, line);
                    continue;
                }
                String left = line.substring(0, eq).trim();
                String right = line.substring(eq + 1).trim();
                ResourceLocation biomeId;
                try {
                    biomeId = ResourceLocation.parse(right);
                } catch (Exception e) {
                    LOGGER.warn("[{}] Bad biome id '{}': {}", MODID, right, e.toString());
                    continue;
                }

                if (left.equals("*")) {
                    wildcard = biomeId;
                    continue;
                }

                if (left.startsWith("#")) {
                    String tagPath = left.substring(1); // remove '#'
                    try {
                        ResourceLocation tagId = ResourceLocation.parse(tagPath);
                        tags.put(tagId, biomeId);
                    } catch (Exception e) {
                        LOGGER.warn("[{}] Bad tag id in '{}': {}", MODID, left, e.toString());
                    }
                    continue;
                }

                try {
                    ResourceLocation blockId = ResourceLocation.parse(left);
                    exact.put(blockId, biomeId);
                    if (!ForgeRegistries.BLOCKS.containsKey(blockId)) {
                        LOGGER.warn("[{}] Mapping references unknown block id: {}", MODID, blockId);
                    }
                } catch (Exception e) {
                    LOGGER.warn("[{}] Bad block id in '{}': {}", MODID, left, e.toString());
                }
            }

            EXACT = Map.copyOf(exact);
            TAGS  = Map.copyOf(tags);
            WILDCARD = wildcard;

            LOGGER.info("[{}] Loaded mappings: {} exact, {} tags{}",
                    MODID, EXACT.size(), TAGS.size(), WILDCARD != null ? ", wildcard set" : "");
        }

        static ResourceLocation resolveTargetBiomeId(Level level, net.minecraft.world.level.block.Block block) {
            ResourceLocation key = ForgeRegistries.BLOCKS.getKey(block);
            if (key != null) {
                ResourceLocation hit = EXACT.get(key);
                if (hit != null) return hit;
            }
            ITagManager<net.minecraft.world.level.block.Block> tagManager = ForgeRegistries.BLOCKS.tags();
            if (tagManager != null) {
                for (var entry : TAGS.entrySet()) {
                    var tagKey = net.minecraft.tags.TagKey.create(ForgeRegistries.Keys.BLOCKS, entry.getKey());
                    if (block.builtInRegistryHolder().is(tagKey)) {
                        return entry.getValue();
                    }
                }
            }
            return WILDCARD;
        }

        public static int maxChunks() { return MAX_CHUNKS_TO_CONVERT.get(); }
        public static boolean forceWholeChunks() { return FORCE_WHOLE_CHUNKS_AT_BORDER.get(); }
    }

    @Mod.EventBusSubscriber(modid = MODID, bus = Mod.EventBusSubscriber.Bus.MOD)
    public static class ConfigEvents {
        @SubscribeEvent
        public static void onLoad(ModConfigEvent.Loading e) {
            if (e.getConfig().getModId().equals(MODID)) Config.parse();
        }
        @SubscribeEvent
        public static void onReload(ModConfigEvent.Reloading e) {
            if (e.getConfig().getModId().equals(MODID)) Config.parse();
        }
    }

    @Mod.EventBusSubscriber(modid = MODID, bus = Mod.EventBusSubscriber.Bus.FORGE)
    public static class BiomeOnBlockPlaced {

        @SubscribeEvent
        public static void onPlace(BlockEvent.EntityPlaceEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer)) return;
            Level level = (Level) event.getLevel();
            if (level.isClientSide()) return;

            var placedState = event.getPlacedBlock();
            var block = placedState.getBlock();

            ResourceLocation targetBiomeId = Config.resolveTargetBiomeId(level, block);
            if (targetBiomeId == null) return;

            ServerLevel serverLevel = (ServerLevel) level;
            BlockPos pos = event.getPos();

            Holder<Biome> sourceBiome = serverLevel.getBiome(pos);
            Holder<Biome> targetBiome = resolveBiomeHolder(serverLevel, targetBiomeId);
            if (targetBiome == null) {
                LOGGER.warn("[{}] Target biome not found: {}", MODID, targetBiomeId);
                return;
            }

            floodFillBiome(serverLevel, pos, sourceBiome, targetBiome, Config.maxChunks(), Config.forceWholeChunks());
        }

        private static Holder<Biome> resolveBiomeHolder(ServerLevel level, ResourceLocation id) {
            var reg = level.registryAccess().registryOrThrow(Registries.BIOME);
            return reg.getHolder(ResourceKey.create(Registries.BIOME, id)).orElse(null);
        }

        private static void floodFillBiome(ServerLevel level,
                                           BlockPos origin,
                                           Holder<Biome> source,
                                           Holder<Biome> target,
                                           int maxChunks,
                                           boolean forceWholeChunk) {
            Set<Long> visited = new HashSet<>();
            ArrayDeque<ChunkPos> queue = new ArrayDeque<>();
            queue.add(new ChunkPos(origin));

            int converted = 0;

            while (!queue.isEmpty() && converted < maxChunks) {
                ChunkPos cp = queue.poll();
                if (!visited.add(cp.toLong())) continue;

                LevelChunk chunk = level.getChunkSource().getChunkNow(cp.x, cp.z);
                if (chunk == null) continue;

                boolean touched = convertChunkBiomes(level, chunk, source, target, forceWholeChunk);
                if (touched) {
                    converted++;
                    flushBiomeUpdate(level, chunk);
                } else {
                    if (!forceWholeChunk) continue;
                }

                queue.add(new ChunkPos(cp.x + 1, cp.z));
                queue.add(new ChunkPos(cp.x - 1, cp.z));
                queue.add(new ChunkPos(cp.x, cp.z + 1));
                queue.add(new ChunkPos(cp.x, cp.z - 1));
            }

            LOGGER.info("[{}] Converted {} chunk(s){}", MODID, converted, converted >= maxChunks ? " (hit cap)" : "");
        }

        private static boolean convertChunkBiomes(ServerLevel level,
                                                  LevelChunk chunk,
                                                  Holder<Biome> source,
                                                  Holder<Biome> target,
                                                  boolean forceWholeChunk) {

            final var sampler = level.getChunkSource().randomState().sampler();
            final int baseQuartX = QuartPos.fromBlock(chunk.getPos().getMinBlockX());
            final int baseQuartY = QuartPos.fromBlock(level.getMinBuildHeight());
            final int baseQuartZ = QuartPos.fromBlock(chunk.getPos().getMinBlockZ());

            boolean anyTouched = false;

            for (LevelChunkSection section : chunk.getSections()) {
                if (section == null) continue;

                final boolean[] touched = new boolean[] { false };

                BiomeResolver resolver = (qx, qy, qz, ignored) -> {
                    int lx = qx - baseQuartX;
                    int ly = qy - baseQuartY;
                    int lz = qz - baseQuartZ;
                    if (lx >= 0 && lx < 4 && ly >= 0 && ly < 4 && lz >= 0 && lz < 4) {
                        var current = section.getNoiseBiome(lx, ly, lz);
                        if (forceWholeChunk || current == source) {
                            if (current != target) touched[0] = true;
                            return target;
                        } else {
                            return current;
                        }
                    }
                    // Keep existing if out of range (shouldn’t happen)
                    return section.getNoiseBiome(Math.max(0, Math.min(3, lx)),
                            Math.max(0, Math.min(3, ly)),
                            Math.max(0, Math.min(3, lz)));
                };

                section.fillBiomesFromNoise(resolver, sampler, baseQuartX, baseQuartY, baseQuartZ);
                if (touched[0]) anyTouched = true;
            }

            if (anyTouched) chunk.setUnsaved(true);
            return anyTouched;
        }

        private static void flushBiomeUpdate(ServerLevel level, LevelChunk chunk) {
            level.getChunkSource().chunkMap.resendBiomesForChunks(java.util.List.of(chunk));
        }
    }
}
