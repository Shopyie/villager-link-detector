package com.villagerlinkdetector;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;

public final class LinkStore {
	public enum Confidence {
		CONFIRMED,
		PROBABLE
	}

	public enum Source {
		SOUND,
		PROFESSION_CHANGE,
		HEURISTIC,
		SLEEP
	}

	public record LinkRecord(
		UUID villagerUuid,
		BlockPos pos,
		ResourceKey<VillagerProfession> profession,
		Confidence confidence,
		Source source,
		long lastUpdatedMs,
		long lastWorkedMs
	) {
	}

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final long SAVE_DEBOUNCE_MS = 5000L;
	private static final long WORK_SAVE_INTERVAL_MS = 60_000L;

	private final ConcurrentHashMap<UUID, LinkRecord> jobLinks = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<BlockPos, Set<UUID>> jobPosOwners = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<UUID, LinkRecord> bedLinks = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<BlockPos, UUID> bedPosOwner = new ConcurrentHashMap<>();

	private Path currentPath;
	private boolean dirty;
	private boolean workDirty;
	private long lastSaveMs;
	private long dirtySinceMs;

	public synchronized boolean putJobLink(
		UUID villagerUuid,
		BlockPos pos,
		ResourceKey<VillagerProfession> prof,
		Confidence conf,
		Source src
	) {
		if (villagerUuid == null || pos == null || prof == null || conf == null || src == null) {
			return false;
		}
		BlockPos imm = pos.immutable();
		LinkRecord existing = jobLinks.get(villagerUuid);
		if (existing != null && existing.confidence() == Confidence.CONFIRMED && conf == Confidence.PROBABLE) {
			return false;
		}

		// Probable links never overwrite a confirmed owner; a new confirmed link evicts stale owners.
		if (conf == Confidence.PROBABLE && hasConfirmedJobLinkByOther(imm, villagerUuid)) return false;
		Set<UUID> owners = jobPosOwners.get(imm);
		if (conf == Confidence.CONFIRMED && owners != null) {
			for (UUID other : List.copyOf(owners)) {
				if (!other.equals(villagerUuid)) removeJobLinkInternal(other);
			}
		}

		long now = System.currentTimeMillis();
		long workedMs = src == Source.SOUND
			? now
			: (existing != null && existing.pos().equals(imm) ? existing.lastWorkedMs() : 0L);

		if (existing != null
			&& existing.pos().equals(imm)
			&& Objects.equals(existing.profession(), prof)
			&& existing.confidence() == conf
			&& existing.source() == src) {
			jobLinks.put(villagerUuid, new LinkRecord(villagerUuid, imm, prof, conf, src, now, workedMs));
			if (src == Source.SOUND) workDirty = true;
			return false;
		}

		if (existing != null && !existing.pos().equals(imm)) {
			removeOwnerFromPos(existing.pos(), villagerUuid);
		}
		LinkRecord rec = new LinkRecord(villagerUuid, imm, prof, conf, src, now, workedMs);
		jobLinks.put(villagerUuid, rec);
		jobPosOwners.computeIfAbsent(imm, k -> ConcurrentHashMap.newKeySet()).add(villagerUuid);
		markDirty(now);
		return true;
	}

	public synchronized void recordWorked(UUID villagerUuid, BlockPos pos) {
		LinkRecord existing = jobLinks.get(villagerUuid);
		if (existing == null || !existing.pos().equals(pos)) {
			return;
		}
		long now = System.currentTimeMillis();
		jobLinks.put(
			villagerUuid,
			new LinkRecord(villagerUuid, existing.pos(), existing.profession(), existing.confidence(), existing.source(), now, now)
		);
		workDirty = true;
	}

	public synchronized boolean putBedLink(UUID villagerUuid, BlockPos bedHeadPos) {
		if (villagerUuid == null || bedHeadPos == null) {
			return false;
		}
		BlockPos imm = bedHeadPos.immutable();
		long now = System.currentTimeMillis();
		LinkRecord existing = bedLinks.get(villagerUuid);
		if (existing != null && existing.pos().equals(imm)) {
			bedLinks.put(villagerUuid, new LinkRecord(villagerUuid, imm, null, Confidence.CONFIRMED, Source.SLEEP, now, 0L));
			return false;
		}

		if (existing != null) {
			bedPosOwner.remove(existing.pos(), villagerUuid);
		}
		UUID prevOwner = bedPosOwner.get(imm);
		if (prevOwner != null && !prevOwner.equals(villagerUuid)) {
			bedLinks.remove(prevOwner);
		}
		bedLinks.put(villagerUuid, new LinkRecord(villagerUuid, imm, null, Confidence.CONFIRMED, Source.SLEEP, now, 0L));
		bedPosOwner.put(imm, villagerUuid);
		markDirty(now);
		return true;
	}

	public synchronized boolean removeJobLink(UUID villagerUuid) {
		if (removeJobLinkInternal(villagerUuid)) {
			markDirty(System.currentTimeMillis());
			return true;
		}
		return false;
	}

	public synchronized boolean removeBedLink(UUID villagerUuid) {
		LinkRecord removed = bedLinks.remove(villagerUuid);
		if (removed != null) {
			bedPosOwner.remove(removed.pos(), villagerUuid);
			markDirty(System.currentTimeMillis());
			return true;
		}
		return false;
	}

	public synchronized void removeAllForVillager(UUID villagerUuid) {
		boolean changed = removeJobLinkInternal(villagerUuid);
		LinkRecord bed = bedLinks.remove(villagerUuid);
		if (bed != null) {
			bedPosOwner.remove(bed.pos(), villagerUuid);
			changed = true;
		}
		if (changed) {
			markDirty(System.currentTimeMillis());
		}
	}

	public synchronized int clearAtPos(BlockPos pos) {
		int removed = 0;
		Set<UUID> owners = jobPosOwners.get(pos);
		if (owners != null) {
			for (UUID id : List.copyOf(owners)) {
				if (removeJobLinkInternal(id)) {
					removed++;
				}
			}
		}
		UUID bedOwner = bedPosOwner.remove(pos);
		if (bedOwner != null && bedLinks.remove(bedOwner) != null) {
			removed++;
		}
		if (removed > 0) {
			markDirty(System.currentTimeMillis());
		}
		return removed;
	}

	public synchronized int clearProbable() {
		int removed = 0;
		for (LinkRecord rec : List.copyOf(jobLinks.values())) {
			if (rec.confidence() == Confidence.PROBABLE && removeJobLinkInternal(rec.villagerUuid())) {
				removed++;
			}
		}
		if (removed > 0) {
			markDirty(System.currentTimeMillis());
		}
		return removed;
	}

	public synchronized int clearAll() {
		int removed = jobLinks.size() + bedLinks.size();
		if (removed == 0) {
			return 0;
		}
		jobLinks.clear();
		jobPosOwners.clear();
		bedLinks.clear();
		bedPosOwner.clear();
		markDirty(System.currentTimeMillis());
		return removed;
	}

	public synchronized int clearInRadius(Vec3 center, double radius, ClientLevel level) {
		double r2 = radius * radius;
		int removed = 0;
		for (LinkRecord rec : List.copyOf(jobLinks.values())) {
			if (isWithinRadius(rec, center, r2, level) && removeJobLinkInternal(rec.villagerUuid())) {
				removed++;
			}
		}
		for (LinkRecord rec : List.copyOf(bedLinks.values())) {
			if (isWithinRadius(rec, center, r2, level)) {
				bedLinks.remove(rec.villagerUuid());
				bedPosOwner.remove(rec.pos(), rec.villagerUuid());
				removed++;
			}
		}
		if (removed > 0) {
			markDirty(System.currentTimeMillis());
		}
		return removed;
	}

	private boolean isWithinRadius(LinkRecord rec, Vec3 center, double r2, ClientLevel level) {
		if (Vec3.atCenterOf(rec.pos()).distanceToSqr(center) <= r2) {
			return true;
		}
		if (level != null) {
			Entity e = level.getEntity(rec.villagerUuid());
			if (e instanceof Villager v && v.position().distanceToSqr(center) <= r2) {
				return true;
			}
		}
		return false;
	}

	private boolean removeJobLinkInternal(UUID villagerUuid) {
		LinkRecord removed = jobLinks.remove(villagerUuid);
		if (removed == null) {
			return false;
		}
		removeOwnerFromPos(removed.pos(), villagerUuid);
		return true;
	}

	private void removeOwnerFromPos(BlockPos pos, UUID villagerUuid) {
		Set<UUID> set = jobPosOwners.get(pos);
		if (set != null) {
			set.remove(villagerUuid);
			if (set.isEmpty()) {
				jobPosOwners.remove(pos, set);
			}
		}
	}

	public LinkRecord getJobLink(UUID villagerUuid) {
		return jobLinks.get(villagerUuid);
	}

	public LinkRecord getBedLink(UUID villagerUuid) {
		return bedLinks.get(villagerUuid);
	}

	public List<LinkRecord> getJobLinksAt(BlockPos pos) {
		Set<UUID> owners = jobPosOwners.get(pos);
		if (owners == null || owners.isEmpty()) {
			return List.of();
		}
		List<LinkRecord> res = new ArrayList<>(owners.size());
		for (UUID id : owners) {
			LinkRecord rec = jobLinks.get(id);
			if (rec != null) {
				res.add(rec);
			}
		}
		return res;
	}

	public LinkRecord getBedLinkAt(BlockPos pos) {
		UUID id = bedPosOwner.get(pos);
		return id != null ? bedLinks.get(id) : null;
	}

	public boolean hasJobLinkAt(BlockPos pos) {
		Set<UUID> owners = jobPosOwners.get(pos);
		return owners != null && !owners.isEmpty();
	}

	public boolean hasConfirmedJobLinkByOther(BlockPos pos, UUID villagerUuid) {
		Set<UUID> owners = jobPosOwners.get(pos);
		if (owners == null || owners.isEmpty()) {
			return false;
		}
		for (UUID id : owners) {
			if (id.equals(villagerUuid)) {
				continue;
			}
			LinkRecord rec = jobLinks.get(id);
			if (rec != null && rec.confidence() == Confidence.CONFIRMED) {
				return true;
			}
		}
		return false;
	}

	public Collection<LinkRecord> allJobLinks() {
		return jobLinks.values();
	}

	public Collection<LinkRecord> allBedLinks() {
		return bedLinks.values();
	}

	public synchronized void switchContext(Minecraft mc, ClientLevel level) {
		saveNow();
		jobLinks.clear();
		jobPosOwners.clear();
		bedLinks.clear();
		bedPosOwner.clear();
		dirty = false;
		dirtySinceMs = 0L;
		workDirty = false;
		lastSaveMs = System.currentTimeMillis();
		currentPath = resolveSavePath(mc, level);
		if (currentPath != null) {
			load(currentPath);
		}
	}

	public synchronized void tickSave() {
		long now = System.currentTimeMillis();
		if ((dirty && now - dirtySinceMs >= SAVE_DEBOUNCE_MS)
				|| (workDirty && now - lastSaveMs >= WORK_SAVE_INTERVAL_MS)) {
			saveNow();
		}
	}

	public synchronized void saveNow() {
		if ((!dirty && !workDirty) || currentPath == null) return;

		List<StoredEntry> jobs = new ArrayList<>(jobLinks.size());
		for (LinkRecord r : jobLinks.values()) {
			jobs.add(StoredEntry.from(r));
		}
		List<StoredEntry> beds = new ArrayList<>(bedLinks.size());
		for (LinkRecord r : bedLinks.values()) {
			beds.add(StoredEntry.from(r));
		}
		SaveFile file = new SaveFile(jobs, beds);
		try {
			Path parent = currentPath.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			Path temp = currentPath.resolveSibling(currentPath.getFileName() + ".tmp");
			Files.writeString(temp, GSON.toJson(file));
			try {
				Files.move(temp, currentPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			} catch (AtomicMoveNotSupportedException | AccessDeniedException unsupported) {
				Files.move(temp, currentPath, StandardCopyOption.REPLACE_EXISTING);
			}
			workDirty = false;
			lastSaveMs = System.currentTimeMillis();
			dirty = false;
			dirtySinceMs = 0L;
		} catch (IOException e) {
			dirtySinceMs = lastSaveMs = System.currentTimeMillis();
			VillagerLinkDetector.LOGGER.warn("Failed to save links to {}", currentPath, e);
		}
	}

	private void load(Path path) {
		if (!Files.isRegularFile(path)) {
			return;
		}
		try {
			String raw = Files.readString(path);
			SaveFile file = GSON.fromJson(raw, SaveFile.class);
			if (file == null) {
				return;
			}
			if (file.jobs != null) {
				for (StoredEntry entry : file.jobs) {
					LinkRecord rec = entry != null ? entry.toRecord(false) : null;
					if (rec == null) {
						continue;
					}
					LinkRecord old = jobLinks.get(rec.villagerUuid());
					if (old != null && (old.confidence() == Confidence.CONFIRMED
							|| rec.confidence() == Confidence.PROBABLE)) continue;
					if (hasConfirmedJobLinkByOther(rec.pos(), rec.villagerUuid())) continue;
					if (rec.confidence() == Confidence.CONFIRMED) {
						for (LinkRecord other : getJobLinksAt(rec.pos())) removeJobLinkInternal(other.villagerUuid());
					}
					removeJobLinkInternal(rec.villagerUuid());
					jobLinks.put(rec.villagerUuid(), rec);
					jobPosOwners.computeIfAbsent(rec.pos(), k -> ConcurrentHashMap.newKeySet()).add(rec.villagerUuid());
				}
			}
			if (file.beds != null) {
				for (StoredEntry entry : file.beds) {
					LinkRecord rec = entry != null ? entry.toRecord(true) : null;
					if (rec == null) {
						continue;
					}
					if (bedLinks.containsKey(rec.villagerUuid()) || bedPosOwner.containsKey(rec.pos())) continue;
					bedLinks.put(rec.villagerUuid(), rec);
					bedPosOwner.put(rec.pos(), rec.villagerUuid());
				}
			}
		} catch (IOException | JsonParseException e) {
			VillagerLinkDetector.LOGGER.warn("Failed to load links from {}", path, e);
		}
	}

	private void markDirty(long now) {
		if (!dirty) {
			dirty = true;
			dirtySinceMs = now;
		}
	}

	private static Path resolveSavePath(Minecraft mc, ClientLevel level) {
		if (mc == null || level == null) {
			return null;
		}
		String serverDir;
		ServerData srv = mc.getCurrentServer();
		if (srv != null && srv.isRealm()) {
			String realmKey = (srv.name != null && !srv.name.isBlank()) ? srv.name : srv.ip;
			serverDir = "realm_" + sanitize(realmKey);
		} else if (srv != null && srv.ip != null && !srv.ip.isBlank()) {
			serverDir = sanitize(srv.ip);
		} else if (mc.hasSingleplayerServer() && mc.getSingleplayerServer() != null) {
			Path worldRoot = mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT).normalize();
			Path folder = worldRoot.getFileName();
			serverDir = sanitize(folder != null ? folder.toString() : "singleplayer");
		} else {
			return null;
		}
		String dimFile = sanitize(level.dimension().identifier().toString()) + ".json";
		return FabricLoader.getInstance()
			.getConfigDir()
			.resolve(VillagerLinkDetector.MOD_ID)
			.resolve(serverDir)
			.resolve(dimFile);
	}

	private static String sanitize(String input) {
		if (input == null || input.isBlank()) {
			return "unknown";
		}
		String cleaned = input.replaceAll("[^\\p{L}\\p{N}._-]", "_").replaceAll("^[.\\s]+|[.\\s]+$", "");
		if (cleaned.isEmpty()) {
			return "unknown";
		}
		// Guard Windows reserved device names (CON, NUL, COM1..9, LPT1..9).
		if (cleaned.matches("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?")) {
			return "_" + cleaned;
		}
		return cleaned;
	}

	private record SaveFile(List<StoredEntry> jobs, List<StoredEntry> beds) {
	}

	private record StoredEntry(
		String uuid,
		int x,
		int y,
		int z,
		String profession,
		String confidence,
		String source,
		long lastUpdatedMs,
		long lastWorkedMs
	) {
		static StoredEntry from(LinkRecord r) {
			return new StoredEntry(
				r.villagerUuid().toString(),
				r.pos().getX(),
				r.pos().getY(),
				r.pos().getZ(),
				r.profession() != null ? r.profession().identifier().toString() : null,
				r.confidence().name(),
				r.source().name(),
				r.lastUpdatedMs(),
				r.lastWorkedMs()
			);
		}

		LinkRecord toRecord(boolean bed) {
			if (uuid == null || confidence == null || source == null) {
				return null;
			}
			UUID id;
			try {
				id = UUID.fromString(uuid);
			} catch (IllegalArgumentException e) {
				return null;
			}
			Confidence conf = parseConfidence(confidence);
			Source src = parseSource(source);
			if (conf == null || src == null) {
				return null;
			}
			ResourceKey<VillagerProfession> profKey = null;
			if (!bed) {
				if (profession == null) {
					return null;
				}
				Identifier profId = Identifier.tryParse(profession);
				if (profId == null) {
					return null;
				}
				profKey = ResourceKey.create(Registries.VILLAGER_PROFESSION, profId);
			}
			return new LinkRecord(id, new BlockPos(x, y, z), profKey, conf, src, lastUpdatedMs, Math.max(0L, lastWorkedMs));
		}

		private static Confidence parseConfidence(String val) {
			for (Confidence c : Confidence.values()) {
				if (c.name().equals(val)) {
					return c;
				}
			}
			return null;
		}

		private static Source parseSource(String val) {
			for (Source s : Source.values()) {
				if (s.name().equals(val)) {
					return s;
				}
			}
			return null;
		}
	}
}
