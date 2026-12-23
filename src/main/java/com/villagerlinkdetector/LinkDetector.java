package com.villagerlinkdetector;

import com.villagerlinkdetector.LinkStore.Confidence;
import com.villagerlinkdetector.LinkStore.LinkRecord;
import com.villagerlinkdetector.LinkStore.Source;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.entity.npc.VillagerProfession;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

public final class LinkDetector {
	private static final double SOUND_ENTITY_RADIUS_SQR = 1.0;
	private static final double SOUND_STATION_RADIUS = 2.2;
	private static final int SOUND_DELAY_TICKS = 7;
	private static final double EVENT14_STATION_RADIUS = 2.5;
	private static final double NATURAL_FALLBACK_RADIUS = 48.0;
	private static final long EVENT14_WINDOW_TICKS = 20L;
	private static final long BROKEN_STATION_WINDOW_TICKS = 600L;
	private static final long SPAWN_DATA_GRACE_TICKS = 5L;
	private static final long PLACED_WATCH_MS = 60_000L;
	private static final long HIJACK_HIGHLIGHT_MS = 8_000L;
	private static final long HIJACK_DEDUPE_MS = 10_000L;
	private static final double HIJACK_NEARBY_SQR = 24.0 * 24.0;

	public record HijackHighlight(UUID villagerUuid, BlockPos pos, long expiresAtMs) {
	}

	private record PendingSound(
		UUID villagerUuid,
		ResourceKey<VillagerProfession> prof,
		List<BlockPos> candidates,
		long resolveTick
	) {
	}

	private final WorkstationIndex index;
	private final LinkStore store;
	private final ModConfig cfg;

	private final Map<UUID, ResourceKey<VillagerProfession>> cachedProf = new HashMap<>();
	private final Map<UUID, Long> firstSeenTick = new HashMap<>();
	private final Map<UUID, Long> lastEvent14Tick = new HashMap<>();
	private final Map<UUID, Long> lastBrokenStationTick = new HashMap<>();
	private final Map<BlockPos, Long> recentlyPlaced = new HashMap<>();
	private final Map<UUID, Long> lastAlertMs = new HashMap<>();
	private final List<PendingSound> pendingSounds = new ArrayList<>();
	private final List<HijackHighlight> hijacks = new CopyOnWriteArrayList<>();
	private long tickCount;

	public LinkDetector(WorkstationIndex index, LinkStore store, ModConfig cfg) {
		this.index = index;
		this.store = store;
		this.cfg = cfg;
	}

	private static final Map<UUID, Integer> ENTITY_IDS = new java.util.concurrent.ConcurrentHashMap<>();

	public static ResourceKey<VillagerProfession> professionOf(Villager villager) {
		return WorkstationIndex.profKey(villager.getVillagerData().getProfession());
	}

	public static Villager findVillager(ClientLevel level, UUID uuid) {
		Integer id = ENTITY_IDS.get(uuid);
		if (id != null && level.getEntity(id) instanceof Villager v && uuid.equals(v.getUUID())) {
			return v;
		}
		for (Entity e : level.entitiesForRendering()) {
			if (e instanceof Villager v && uuid.equals(v.getUUID())) {
				ENTITY_IDS.put(uuid, v.getId());
				return v;
			}
		}
		return null;
	}

	public List<HijackHighlight> activeHijacks() {
		if (hijacks.isEmpty()) {
			return List.of();
		}
		long now = System.currentTimeMillis();
		List<HijackHighlight> active = new ArrayList<>(hijacks.size());
		for (HijackHighlight h : hijacks) {
			if (h.expiresAtMs() > now) {
				active.add(h);
			}
		}
		return active;
	}

	public void onWorkSound(ClientLevel level, SoundEvent sound, double x, double y, double z) {
		ResourceKey<VillagerProfession> prof = WorkstationIndex.professionForSound(sound);
		if (prof == null || level == null) {
			return;
		}

		Villager bestVillager = null;
		double bestD2 = SOUND_ENTITY_RADIUS_SQR;
		boolean tied = false;
		for (Entity e : level.entitiesForRendering()) {
			if (!(e instanceof Villager v) || !v.isAlive() || v.isDeadOrDying()) {
				continue;
			}
			if (!prof.equals(professionOf(v))) {
				continue;
			}
			double d2 = v.position().distanceToSqr(x, y, z);
			if (d2 > SOUND_ENTITY_RADIUS_SQR) {
				continue;
			}
			if (bestVillager != null && Math.abs(d2 - bestD2) < 1e-6) {
				tied = true;
			} else if (d2 <= bestD2) {
				tied = false;
				bestD2 = d2;
				bestVillager = v;
			}
		}
		if (bestVillager == null || tied) {
			return;
		}

		UUID uuid = bestVillager.getUUID();
		List<BlockPos> candidates = index.findInRadius(level, bestVillager.position(), SOUND_STATION_RADIUS, prof);
		removePendingSound(uuid);
		if (candidates.isEmpty()) {
			return;
		}
		LinkRecord cur = store.getJobLink(uuid);
		if (cur != null && cur.confidence() == Confidence.CONFIRMED && candidates.contains(cur.pos())) {
			store.recordWorked(uuid, cur.pos());
			return;
		}
		if (candidates.size() == 1) {
			store.putJobLink(uuid, candidates.getFirst(), prof, Confidence.CONFIRMED, Source.SOUND);
			return;
		}

		List<BlockPos> pool = filterNotConfirmedByOthers(candidates, uuid);
		if (pool.isEmpty()) {
			// Every candidate is marked confirmed by another villager, so at least one cached link is stale.
			pool = candidates;
		}
		if (pool.size() == 1) {
			store.putJobLink(uuid, pool.getFirst(), prof, Confidence.CONFIRMED, Source.SOUND);
			return;
		}

		// Delay choice briefly so server-driven head rotation settles toward LOOK_TARGET.
		pendingSounds.add(new PendingSound(uuid, prof, List.copyOf(pool), tickCount + SOUND_DELAY_TICKS));
	}

	public void onVillagerEntityEvent(Villager villager, byte id) {
		if (id == 3) {
			invalidateDeadVillager(villager.getUUID());
			return;
		}
		if (id != 14 || !(villager.level() instanceof ClientLevel level)) {
			return;
		}

		UUID uuid = villager.getUUID();
		lastEvent14Tick.put(uuid, tickCount);

		ResourceKey<VillagerProfession> prof = professionOf(villager);
		if (!WorkstationIndex.isWorkingProfession(prof)) {
			return;
		}
		ResourceKey<VillagerProfession> prev = cachedProf.get(uuid);
		if (!prof.equals(prev)) {
			return;
		}

		List<BlockPos> unlinked = filterUnlinked(index.findInRadius(level, villager.position(), EVENT14_STATION_RADIUS, prof));
		if (unlinked.isEmpty()) {
			return;
		}

		boolean oldBroken = false;
		LinkRecord cur = store.getJobLink(uuid);
		if (cur != null && isChunkLoaded(level, cur.pos())) {
			if (!WorkstationIndex.isMatchingBlock(level.getBlockState(cur.pos()), prof)) {
				store.removeJobLink(uuid);
				cur = null;
				oldBroken = true;
			}
		}
		Long brokenTick = lastBrokenStationTick.get(uuid);
		if (brokenTick != null && tickCount - brokenTick <= BROKEN_STATION_WINDOW_TICKS) {
			oldBroken = true;
		}

		BlockPos nearest = findNearest(unlinked, villager.position());
		// Happy particles also accompany other events. Never move a confirmed link on that alone.
		if (cur != null && cur.confidence() == Confidence.CONFIRMED) {
			return;
		}
		Confidence conf = (unlinked.size() == 1 && oldBroken) ? Confidence.CONFIRMED : Confidence.PROBABLE;
		if (store.putJobLink(uuid, nearest, prof, conf, Source.HEURISTIC)) {
			lastBrokenStationTick.remove(uuid);
			maybeNotifyHijack(villager, nearest, prof);
		}
	}

	public void onBlockUpdate(ClientLevel level, BlockPos pos, BlockState state, boolean newlyPlaced) {
		BlockPos imm = pos.immutable();
		List<LinkRecord> jobs = store.getJobLinksAt(imm);
		if (!jobs.isEmpty()) {
			for (LinkRecord rec : jobs) {
				if (!WorkstationIndex.isMatchingBlock(state, rec.profession())) {
					if (store.removeJobLink(rec.villagerUuid())) {
						lastBrokenStationTick.put(rec.villagerUuid(), tickCount);
					}
				}
			}
		}
		LinkRecord bed = store.getBedLinkAt(imm);
		if (bed != null && !WorkstationIndex.isBedHead(state)) {
			store.removeBedLink(bed.villagerUuid());
		}

		if (WorkstationIndex.isWorkstationState(state)) {
			if (newlyPlaced && !store.hasJobLinkAt(imm)) {
				recentlyPlaced.put(imm, System.currentTimeMillis());
			}
		} else {
			recentlyPlaced.remove(imm);
		}
	}

	public void onEntityLoad(Entity entity) {
		if (entity instanceof Villager v) {
			UUID uuid = v.getUUID();
			ENTITY_IDS.put(uuid, v.getId());
			firstSeenTick.put(uuid, tickCount);
			cachedProf.put(uuid, professionOf(v));
		}
	}

	public void onEntityUnload(Entity entity) {
		if (entity instanceof Villager v) {
			UUID uuid = v.getUUID();
			ENTITY_IDS.remove(uuid);
			if (v.isDeadOrDying()) {
				invalidateDeadVillager(uuid);
				return;
			}
			// Keep persistent links when a villager simply leaves entity tracking range.
			cachedProf.remove(uuid);
			firstSeenTick.remove(uuid);
			lastEvent14Tick.remove(uuid);
			removePendingSound(uuid);
		}
	}

	public void tick(ClientLevel level) {
		if (level == null) {
			return;
		}
		tickCount++;
		resolvePendingSounds(level);

		for (Entity e : level.entitiesForRendering()) {
			if (!(e instanceof Villager v)) {
				continue;
			}
			UUID uuid = v.getUUID();
			if (v.isDeadOrDying()) {
				invalidateDeadVillager(uuid);
				continue;
			}

			firstSeenTick.putIfAbsent(uuid, tickCount);
			ResourceKey<VillagerProfession> prof = professionOf(v);
			ResourceKey<VillagerProfession> prev = cachedProf.put(uuid, prof);

			if (prev != null && !prev.equals(prof)) {
				handleProfessionTransition(level, v, uuid, prev, prof);
			} else {
				LinkRecord existing = store.getJobLink(uuid);
				if (existing != null && !prof.equals(existing.profession())) {
					// Delay invalidating NONE on freshly spawned entities until initial synched metadata arrives.
					long seenAge = tickCount - firstSeenTick.getOrDefault(uuid, tickCount);
					if (!prof.equals(WorkstationIndex.PROF_NONE) || seenAge >= SPAWN_DATA_GRACE_TICKS) {
						store.removeJobLink(uuid);
					}
				}
			}

			if (v.getPose() == Pose.SLEEPING) {
				v.getSleepingPos().ifPresent(rawPos -> store.putBedLink(uuid, resolveBedPos(level, rawPos)));
			}
		}

		if (tickCount % 20L == 0L) {
			validateLoadedBlocks(level);
			purgeExpiredTransient();
		}
	}

	public void reset() {
		ENTITY_IDS.clear();
		cachedProf.clear();
		firstSeenTick.clear();
		lastEvent14Tick.clear();
		lastBrokenStationTick.clear();
		recentlyPlaced.clear();
		lastAlertMs.clear();
		pendingSounds.clear();
		hijacks.clear();
		tickCount = 0L;
	}

	private void handleProfessionTransition(
		ClientLevel level,
		Villager v,
		UUID uuid,
		ResourceKey<VillagerProfession> prev,
		ResourceKey<VillagerProfession> next
	) {
		LinkRecord existing = store.getJobLink(uuid);
		if (existing != null && !next.equals(existing.profession())) {
			store.removeJobLink(uuid);
		}
		if (!prev.equals(WorkstationIndex.PROF_NONE) || !WorkstationIndex.isWorkingProfession(next)) {
			return;
		}
		Long evTick = lastEvent14Tick.get(uuid);
		if (evTick == null || tickCount - evTick > EVENT14_WINDOW_TICKS) {
			return;
		}

		List<BlockPos> allNear = index.findInRadius(level, v.position(), EVENT14_STATION_RADIUS, next);
		List<BlockPos> near = filterUnlinked(allNear);
		if (near.size() == 1) {
			BlockPos target = near.getFirst();
			if (store.putJobLink(uuid, target, next, Confidence.CONFIRMED, Source.PROFESSION_CHANGE)) {
				maybeNotifyHijack(v, target, next);
			}
			return;
		}
		if (near.size() > 1) {
			BlockPos target = findNearest(near, v.position());
			if (store.putJobLink(uuid, target, next, Confidence.PROBABLE, Source.PROFESSION_CHANGE)) {
				maybeNotifyHijack(v, target, next);
			}
			return;
		}
		if (!allNear.isEmpty()) {
			// Avoid 48m fallback when a matching station is right next to the villager with a stale offline owner.
			List<BlockPos> staleNear = new ArrayList<>(allNear.size());
			for (BlockPos pos : allNear) {
				if (!isStationOwnerPresentNearby(level, pos, uuid)) {
					staleNear.add(pos);
				}
			}
			if (staleNear.size() == 1) {
				BlockPos target = staleNear.getFirst();
				if (store.putJobLink(uuid, target, next, Confidence.CONFIRMED, Source.PROFESSION_CHANGE)) {
					maybeNotifyHijack(v, target, next);
				}
			} else if (staleNear.size() > 1) {
				BlockPos target = findNearest(staleNear, v.position());
				if (store.putJobLink(uuid, target, next, Confidence.PROBABLE, Source.PROFESSION_CHANGE)) {
					maybeNotifyHijack(v, target, next);
				}
			}
			return;
		}

		List<BlockPos> far = filterUnlinked(index.findInRadius(level, v.position(), NATURAL_FALLBACK_RADIUS, next));
		if (!far.isEmpty()) {
			BlockPos target = findNearest(far, v.position());
			if (store.putJobLink(uuid, target, next, Confidence.PROBABLE, Source.HEURISTIC)) {
				maybeNotifyHijack(v, target, next);
			}
		}
	}

	private void maybeNotifyHijack(Villager villager, BlockPos pos, ResourceKey<VillagerProfession> prof) {
		if (!cfg.showHijackAlerts) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null) {
			return;
		}

		long now = System.currentTimeMillis();
		Long placedAt = recentlyPlaced.remove(pos);
		boolean placedRecently = placedAt != null && (now - placedAt <= PLACED_WATCH_MS);
		boolean nearby = player.position().distanceToSqr(Vec3.atCenterOf(pos)) <= HIJACK_NEARBY_SQR;
		if (!placedRecently || !nearby || mc.crosshairPickEntity == villager) {
			return;
		}

		UUID uuid = villager.getUUID();
		if (now - lastAlertMs.getOrDefault(uuid, 0L) < HIJACK_DEDUPE_MS) {
			return;
		}
		lastAlertMs.put(uuid, now);
		hijacks.removeIf(h -> h.villagerUuid().equals(uuid));
		hijacks.add(new HijackHighlight(uuid, pos.immutable(), now + HIJACK_HIGHLIGHT_MS));

		double dx = villager.getX() - player.getX();
		double dy = villager.getY() - player.getY();
		double dz = villager.getZ() - player.getZ();
		double dist = player.position().distanceTo(villager.position());
		String dir = relativeDirection(player.getYRot(), dx, dy, dz);
		Component msg = Component.translatable(
			"vld.hijack.alert",
			pos.getX(), pos.getY(), pos.getZ(),
			WorkstationIndex.professionName(prof),
			String.format(Locale.ROOT, "%.1f", dist),
			dir
		);
		player.sendSystemMessage(msg);
		player.displayClientMessage(msg, true);
	}

	private static String relativeDirection(float yawDeg, double dx, double dy, double dz) {
		String vert = dy >= 3.0 ? I18n.get("vld.dir.above") : (dy <= -3.0 ? I18n.get("vld.dir.below") : "");
		if (dx * dx + dz * dz < 0.25) {
			return I18n.get("vld.dir.near") + vert;
		}
		double rad = Math.toRadians(yawDeg);
		double fx = -Math.sin(rad);
		double fz = Math.cos(rad);
		double rx = -Math.cos(rad);
		double rz = -Math.sin(rad);
		double angle = Math.toDegrees(Math.atan2(dx * rx + dz * rz, dx * fx + dz * fz));

		String horiz;
		if (Math.abs(angle) <= 45.0) {
			horiz = I18n.get("vld.dir.front");
		} else if (angle > 45.0 && angle < 135.0) {
			horiz = I18n.get("vld.dir.right");
		} else if (angle < -45.0 && angle > -135.0) {
			horiz = I18n.get("vld.dir.left");
		} else {
			horiz = I18n.get("vld.dir.back");
		}
		return horiz + vert;
	}

	private void resolvePendingSounds(ClientLevel level) {
		if (pendingSounds.isEmpty()) {
			return;
		}
		Iterator<PendingSound> it = pendingSounds.iterator();
		while (it.hasNext()) {
			PendingSound ps = it.next();
			if (tickCount < ps.resolveTick()) {
				continue;
			}
			it.remove();

			Villager v = findVillager(level, ps.villagerUuid());
			if (v == null || !v.isAlive() || v.isDeadOrDying()) {
				continue;
			}
			if (!ps.prof().equals(professionOf(v))) {
				continue;
			}

			List<BlockPos> valid = new ArrayList<>(ps.candidates().size());
			for (BlockPos pos : ps.candidates()) {
				if (isChunkLoaded(level, pos) && WorkstationIndex.isMatchingBlock(level.getBlockState(pos), ps.prof())) {
					valid.add(pos);
				}
			}
			if (valid.isEmpty()) {
				continue;
			}

			LinkRecord current = store.getJobLink(ps.villagerUuid());
			if (current != null && current.confidence() == Confidence.CONFIRMED) {
				if (valid.contains(current.pos())) store.recordWorked(ps.villagerUuid(), current.pos());
				continue;
			}
			List<BlockPos> pool = filterNotConfirmedByOthers(valid, ps.villagerUuid());
			if (pool.isEmpty()) {
				if (valid.size() == 1) {
					store.putJobLink(ps.villagerUuid(), valid.getFirst(), ps.prof(), Confidence.CONFIRMED, Source.SOUND);
				}
				continue;
			}
			BlockPos best = pickBestLookCandidate(v, pool);
			if (best == null) continue;

			// A cleared or broken link no longer counts as corroborating evidence.
			boolean repeatSound = current != null && current.pos().equals(best)
				&& current.profession().equals(ps.prof()) && current.source() == Source.SOUND;
			Confidence conf = repeatSound || (pool.size() == 1 && valid.size() == ps.candidates().size())
				? Confidence.CONFIRMED : Confidence.PROBABLE;
			store.putJobLink(ps.villagerUuid(), best, ps.prof(), conf, Source.SOUND);
		}
	}

	private void validateLoadedBlocks(ClientLevel level) {
		for (LinkRecord rec : List.copyOf(store.allJobLinks())) {
			if (!isChunkLoaded(level, rec.pos())) {
				continue;
			}
			if (!WorkstationIndex.isMatchingBlock(level.getBlockState(rec.pos()), rec.profession())) {
				if (store.removeJobLink(rec.villagerUuid())) {
					lastBrokenStationTick.put(rec.villagerUuid(), tickCount);
				}
			}
		}
		for (LinkRecord rec : List.copyOf(store.allBedLinks())) {
			if (!isChunkLoaded(level, rec.pos())) {
				continue;
			}
			if (!WorkstationIndex.isBedHead(level.getBlockState(rec.pos()))) {
				store.removeBedLink(rec.villagerUuid());
			}
		}
	}

	private void purgeExpiredTransient() {
		long now = System.currentTimeMillis();
		lastBrokenStationTick.values().removeIf(t -> tickCount - t > BROKEN_STATION_WINDOW_TICKS);
		lastAlertMs.values().removeIf(t -> now - t >= HIJACK_DEDUPE_MS);
		if (!recentlyPlaced.isEmpty()) {
			recentlyPlaced.values().removeIf(ts -> now - ts > PLACED_WATCH_MS);
		}
		if (!hijacks.isEmpty()) {
			hijacks.removeIf(h -> h.expiresAtMs() <= now);
		}
	}

	private void invalidateDeadVillager(UUID uuid) {
		store.removeAllForVillager(uuid);
		cachedProf.remove(uuid);
		firstSeenTick.remove(uuid);
		lastEvent14Tick.remove(uuid);
		lastBrokenStationTick.remove(uuid);
		lastAlertMs.remove(uuid);
		hijacks.removeIf(h -> h.villagerUuid().equals(uuid));
		removePendingSound(uuid);
	}

	private void removePendingSound(UUID uuid) {
		pendingSounds.removeIf(p -> p.villagerUuid().equals(uuid));
	}

	private List<BlockPos> filterUnlinked(List<BlockPos> positions) {
		List<BlockPos> res = new ArrayList<>(positions.size());
		for (BlockPos pos : positions) {
			if (!store.hasJobLinkAt(pos)) {
				res.add(pos);
			}
		}
		return res;
	}

	private boolean isStationOwnerPresentNearby(ClientLevel level, BlockPos pos, UUID self) {
		Vec3 center = Vec3.atCenterOf(pos);
		for (LinkRecord rec : store.getJobLinksAt(pos)) {
			if (rec.villagerUuid().equals(self)) {
				continue;
			}
			if (findVillager(level, rec.villagerUuid()) instanceof Villager owner
				&& owner.isAlive()
				&& !owner.isDeadOrDying()
				&& owner.position().distanceToSqr(center) <= 16.0) {
				return true;
			}
		}
		return false;
	}

	private List<BlockPos> filterNotConfirmedByOthers(List<BlockPos> positions, UUID self) {
		List<BlockPos> res = new ArrayList<>(positions.size());
		for (BlockPos pos : positions) {
			if (!store.hasConfirmedJobLinkByOther(pos, self)) {
				res.add(pos);
			}
		}
		return res;
	}

	private static BlockPos pickBestLookCandidate(Villager v, List<BlockPos> candidates) {
		Vec3 eye = v.getEyePosition();
		Vec3 look = v.getViewVector(1.0F).normalize();
		Vec3 pos = v.position();
		BlockPos best = null;
		double bestScore = Double.NEGATIVE_INFINITY;

		for (BlockPos c : candidates) {
			Vec3 center = Vec3.atCenterOf(c);
			Vec3 dir = center.subtract(eye);
			double len = dir.length();
			double dot = len > 1e-6 ? look.dot(dir.scale(1.0 / len)) : 1.0;
			double dist = pos.distanceTo(center);
			double score = dot - 0.15 * dist;
			if (score > bestScore) {
				bestScore = score;
				best = c;
			}
		}
		return best;
	}

	private static BlockPos findNearest(List<BlockPos> positions, Vec3 target) {
		BlockPos best = null;
		double bestD2 = Double.MAX_VALUE;
		for (BlockPos p : positions) {
			double d2 = Vec3.atCenterOf(p).distanceToSqr(target);
			if (d2 < bestD2) {
				bestD2 = d2;
				best = p;
			}
		}
		return best;
	}

	private static BlockPos resolveBedPos(ClientLevel level, BlockPos rawPos) {
		BlockPos imm = rawPos.immutable();
		if (!isChunkLoaded(level, imm)) {
			return null;
		}
		BlockPos head = WorkstationIndex.resolveBedHeadPos(level, imm, level.getBlockState(imm));
		return head;
	}

	private static boolean isChunkLoaded(ClientLevel level, BlockPos pos) {
		return level.getChunkSource().hasChunk(
			SectionPos.blockToSectionCoord(pos.getX()),
			SectionPos.blockToSectionCoord(pos.getZ())
		);
	}
}
