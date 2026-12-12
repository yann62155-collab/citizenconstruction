package fr.citizen.construction;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.GameRules;

import java.io.DataOutputStream;
import java.io.BufferedOutputStream;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

/**
 * Mode « génération de monde » (utilisé seulement par l'atelier GitHub qui fabrique le monde Citizen).
 * Inactif sur un vrai serveur : il ne s'allume qu'avec les propriétés Java
 *   -Dcitizen.monde.releve=fichier.json   relevé du terrain (hauteurs) de zones, puis arrêt ;
 *   -Dcitizen.monde.plans=dossier         pose de tous les plans du dossier (ordre alphabétique), puis arrêt.
 */
public final class AutoMonde {
    private static final int FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static List<Path> files;
    private static int fileIndex;
    private static Plan plan;
    private static int idx, phase;
    private static final Set<Long> forced = new HashSet<>();
    private static boolean done;
    private static long total;

    public static boolean active() {
        return System.getProperty("citizen.monde.plans") != null || System.getProperty("citizen.monde.releve") != null;
    }

    public static void start(MinecraftServer srv) {
        try {
            String rel = System.getProperty("citizen.monde.releve");
            if (rel != null) { releve(srv, Path.of(rel)); }
            String dir = System.getProperty("citizen.monde.plans");
            if (dir != null) {
                try (Stream<Path> s = Files.list(Path.of(dir))) {
                    files = s.filter(p -> p.toString().endsWith(".json")).sorted().toList();
                }
                CitizenConstruction.LOG.info("[AutoMonde] {} plans à poser", files.size());
                srv.getGameRules().getRule(GameRules.RULE_DOMOBSPAWNING).set(false, srv);
                srv.getGameRules().getRule(GameRules.RULE_RANDOMTICKING).set(0, srv);
                return;
            }
        } catch (Exception e) {
            CitizenConstruction.LOG.error("[AutoMonde] erreur", e);
        }
        stop(srv);
    }

    private static void stop(MinecraftServer srv) {
        done = true;
        srv.getGameRules().getRule(GameRules.RULE_DOMOBSPAWNING).set(true, srv);
        srv.getGameRules().getRule(GameRules.RULE_RANDOMTICKING).set(3, srv);
        CitizenConstruction.LOG.info("[AutoMonde] TERMINE ({} blocs) – sauvegarde et arrêt", total);
        srv.saveEverything(false, true, true);
        srv.halt(false);
    }

    /** Relevé : pour chaque zone {nom,x0,z0,x1,z1}, hauteur du sol (sans feuilles), fond marin, bloc de surface. */
    private static void releve(MinecraftServer srv, Path cfg) throws Exception {
        ServerLevel l = srv.overworld();
        Path out = srv.getWorldPath(LevelResource.ROOT).getParent().resolve("releve");
        Files.createDirectories(out);
        JsonArray zones = JsonParser.parseString(Files.readString(cfg)).getAsJsonArray();
        Map<String, Integer> pal = new LinkedHashMap<>();
        for (JsonElement ze : zones) {
            JsonObject z = ze.getAsJsonObject();
            String nom = z.get("nom").getAsString();
            int x0 = z.get("x0").getAsInt(), z0 = z.get("z0").getAsInt(), x1 = z.get("x1").getAsInt(), z1 = z.get("z1").getAsInt();
            int w = x1 - x0 + 1, h = z1 - z0 + 1;
            short[] sol = new short[w * h], fond = new short[w * h];
            short[] bloc = new short[w * h];
            for (int cx = x0 >> 4; cx <= x1 >> 4; cx++) {
                for (int cz = z0 >> 4; cz <= z1 >> 4; cz++) {
                    ChunkAccess c = l.getChunk(cx, cz, ChunkStatus.FULL, true);
                    for (int dx = 0; dx < 16; dx++) for (int dz = 0; dz < 16; dz++) {
                        int x = (cx << 4) + dx, zz = (cz << 4) + dz;
                        if (x < x0 || x > x1 || zz < z0 || zz > z1) continue;
                        int i = (zz - z0) * w + (x - x0);
                        int ys = c.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, dx, dz);
                        int yf = c.getHeight(Heightmap.Types.OCEAN_FLOOR, dx, dz);
                        sol[i] = (short) ys; fond[i] = (short) yf;
                        BlockState st = c.getBlockState(new BlockPos(x, ys, zz));
                        String id = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
                        bloc[i] = (short) (int) pal.computeIfAbsent(id, k -> pal.size());
                    }
                }
                CitizenConstruction.LOG.info("[AutoMonde] relevé {} : colonne de chunks {}", nom, cx);
            }
            try (DataOutputStream o = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(out.resolve(nom + ".bin"))))) {
                o.writeInt(x0); o.writeInt(z0); o.writeInt(w); o.writeInt(h);
                for (short s : sol) o.writeShort(s);
                for (short s : fond) o.writeShort(s);
                for (short s : bloc) o.writeShort(s);
            }
        }
        JsonObject p = new JsonObject();
        pal.forEach(p::addProperty);
        Files.writeString(out.resolve("palette.json"), p.toString());
    }

    public static void tick(MinecraftServer srv) {
        if (done || files == null) return;
        ServerLevel l = srv.overworld();
        try {
            if (plan == null) {
                if (fileIndex >= files.size()) { release(l); stop(srv); return; }
                Path f = files.get(fileIndex++);
                String json = Files.readString(f);
                plan = Plan.compile(json, l, null, Integer.MAX_VALUE);
                idx = 0; phase = 0;
                release(l);
                for (int cx = plan.minX >> 4; cx <= plan.maxX >> 4; cx++)
                    for (int cz = plan.minZ >> 4; cz <= plan.maxZ >> 4; cz++) {
                        l.setChunkForced(cx, cz, true);
                        forced.add(ChunkPos.asLong(cx, cz));
                    }
                JsonObject root = JsonParser.parseString(json).getAsJsonObject();
                if (root.has("spawn")) {
                    JsonArray a = root.getAsJsonArray("spawn");
                    l.setDefaultSpawnPos(new BlockPos(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt()), 0f);
                }
                CitizenConstruction.LOG.info("[AutoMonde] {} « {} » : {} blocs", f.getFileName(), plan.nom, plan.size());
                return;
            }
            int n = plan.size();
            int budget = 60000;
            if (phase == 0) {
                while (budget-- > 0 && idx < n) {
                    int s = plan.states[idx];
                    place(l, plan.positions[idx], plan.palette.get(s), plan.paletteNbt.get(s));
                    idx++;
                }
                if (idx >= n) { phase = 1; idx = 0; }
            } else {
                budget *= 2;
                while (budget-- > 0 && idx < n) {
                    BlockState s = plan.palette.get(plan.states[idx]);
                    long p = plan.positions[idx++];
                    if (!Plan.isConnecting(s)) continue;
                    BlockPos pos = BlockPos.of(p);
                    BlockState cur = l.getBlockState(pos);
                    BlockState fixed = Block.updateFromNeighbourShapes(cur, l, pos);
                    if (fixed != cur) l.setBlock(pos, fixed, FLAGS);
                }
                if (idx >= n) { total += n; plan = null; }
            }
        } catch (Exception e) {
            CitizenConstruction.LOG.error("[AutoMonde] plan ignoré", e);
            plan = null;
        }
    }

    private static void release(ServerLevel l) {
        for (long c : forced) l.setChunkForced(ChunkPos.getX(c), ChunkPos.getZ(c), false);
        forced.clear();
    }

    private static void place(ServerLevel level, long p, BlockState s, CompoundTag nbt) {
        BlockPos pos = BlockPos.of(p);
        BlockState old = level.getBlockState(pos);
        if (old == s && nbt == null) return;
        BlockEntity oldBe = level.getBlockEntity(pos);
        if (oldBe instanceof Container c) c.clearContent();
        level.setBlock(pos, s, FLAGS);
        if (nbt != null) {
            BlockEntity be = level.getBlockEntity(pos);
            if (be != null) {
                CompoundTag t = nbt.copy();
                t.putInt("x", pos.getX()); t.putInt("y", pos.getY()); t.putInt("z", pos.getZ());
                be.loadWithComponents(t, level.registryAccess());
                be.setChanged();
            }
        }
    }
}
