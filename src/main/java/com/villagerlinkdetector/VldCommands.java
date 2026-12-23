package com.villagerlinkdetector;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import com.villagerlinkdetector.LinkStore.Confidence;
import com.villagerlinkdetector.LinkStore.LinkRecord;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.phys.Vec3;

public final class VldCommands {
	private static final List<String> FILTER_SUGGESTIONS;

	static {
		List<String> list = new ArrayList<>();
		list.add("all");
		WorkstationIndex.PROFESSION_BLOCKS.keySet().stream()
			.map(k -> k.identifier().getPath())
			.sorted()
			.forEach(list::add);
		FILTER_SUGGESTIONS = List.copyOf(list);
	}

	private VldCommands() {
	}

	public static void register(
		CommandDispatcher<CommandSourceStack> dispatcher,
		WorkstationIndex index,
		LinkStore store,
		ModConfig cfg
	) {
		dispatcher.register(Commands.literal("vld")
			.executes(ctx -> {
				ctx.getSource().sendSuccess(() -> Component.translatable("vld.cmd.help"), false);
				return 1;
			})
			.then(Commands.literal("stats")
				.executes(ctx -> executeStats(ctx.getSource(), index, store, cfg)))
			.then(Commands.literal("clear")
				.then(Commands.literal("probable")
					.executes(ctx -> {
						int n = store.clearProbable();
						ctx.getSource().sendSuccess(() -> Component.translatable("vld.cmd.clear_probable", n), false);
						return n;
					}))
				.then(Commands.literal("all")
					.executes(ctx -> {
						int n = store.clearAll();
						ctx.getSource().sendSuccess(() -> Component.translatable("vld.cmd.clear_all", n), false);
						return n;
					}))
				.then(Commands.literal("radius")
					.then(Commands.argument("blocks", IntegerArgumentType.integer(1, 128))
						.executes(ctx -> {
							int r = IntegerArgumentType.getInteger(ctx, "blocks");
							CommandSourceStack src = ctx.getSource();
							int n = store.clearInRadius(src.getPosition(), r, Minecraft.getInstance().level);
							src.sendSuccess(() -> Component.translatable("vld.msg.cleared_radius", r, n), false);
							return n;
						}))))
			.then(Commands.literal("filter")
				.then(Commands.argument("profession", StringArgumentType.word())
					.suggests((ctx, builder) -> suggestProfessions(builder))
					.executes(ctx -> executeFilter(ctx.getSource(), cfg, StringArgumentType.getString(ctx, "profession")))))
			.then(Commands.literal("beds")
				.executes(ctx -> {
					cfg.showBeds = !cfg.showBeds;
					cfg.save();
					ctx.getSource().sendSuccess(() -> Component.translatable(
						"vld.cmd.beds", Component.translatable(cfg.showBeds ? "vld.state.on" : "vld.state.off")), false);
					return 1;
				}))
			.then(Commands.literal("stations")
				.executes(ctx -> {
					cfg.showWorkstations = !cfg.showWorkstations;
					cfg.save();
					ctx.getSource().sendSuccess(() -> Component.translatable(
						"vld.cmd.stations", Component.translatable(cfg.showWorkstations ? "vld.state.on" : "vld.state.off")), false);
					return 1;
				}))
			.then(Commands.literal("range")
				.then(Commands.literal("sound")
					.executes(ctx -> {
						cfg.showSoundRange = !cfg.showSoundRange;
						cfg.save();
						ctx.getSource().sendSuccess(() -> Component.translatable(
							"vld.cmd.range_sound", Component.translatable(cfg.showSoundRange ? "vld.state.on" : "vld.state.off")), false);
						return 1;
					}))
				.then(Commands.literal("scan")
					.executes(ctx -> {
						cfg.showScanRange = !cfg.showScanRange;
						cfg.save();
						ctx.getSource().sendSuccess(() -> Component.translatable(
							"vld.cmd.range_scan", Component.translatable(cfg.showScanRange ? "vld.state.on" : "vld.state.off")), false);
						return 1;
					})))
			.then(Commands.literal("config")
				.executes(ctx -> {
					VillagerLinkDetector.requestOpenConfig();
					return 1;
				}))
		);
	}

	private static int executeStats(
		CommandSourceStack src,
		WorkstationIndex index,
		LinkStore store,
		ModConfig cfg
	) {
		Minecraft mc = Minecraft.getInstance();
		ClientLevel level = mc.level;
		LocalPlayer player = mc.player;
		if (level == null || player == null) {
			return 0;
		}

		double r = cfg.nearbyRadius;
		double r2 = r * r;
		Vec3 center = player.position();
		ResourceKey<VillagerProfession> filter = cfg.professionFilter;

		int villagersTotal = 0;
		int confirmed = 0;
		int probable = 0;
		int unboundVillagers = 0;
		for (Entity e : level.entitiesForRendering()) {
			if (!(e instanceof Villager v) || v.isDeadOrDying()) {
				continue;
			}
			if (v.position().distanceToSqr(center) > r2) {
				continue;
			}
			ResourceKey<VillagerProfession> prof = LinkDetector.professionOf(v);
			if (!WorkstationIndex.isWorkingProfession(prof)) {
				continue;
			}
			if (filter != null && !filter.equals(prof)) {
				continue;
			}
			villagersTotal++;
			LinkRecord rec = store.getJobLink(v.getUUID());
			if (rec == null) {
				unboundVillagers++;
			} else if (rec.confidence() == Confidence.CONFIRMED) {
				confirmed++;
			} else {
				probable++;
			}
		}

		List<BlockPos> stations = index.findInRadius(level, center, r, filter);
		int stationsUnlinked = 0;
		int conflicts = 0;
		for (BlockPos pos : stations) {
			int count = store.getJobLinksAt(pos).size();
			if (count == 0) {
				stationsUnlinked++;
			} else if (count > 1) {
				conflicts++;
			}
		}

		int nearbyBeds = 0;
		for (LinkRecord bed : store.allBedLinks()) {
			Entity owner = level.getEntity(bed.villagerUuid());
			if (filter != null && (!(owner instanceof Villager v) || !filter.equals(LinkDetector.professionOf(v)))) {
				continue;
			}
			boolean inRange = Vec3.atCenterOf(bed.pos()).distanceToSqr(center) <= r2
				|| (owner instanceof Villager v && v.position().distanceToSqr(center) <= r2);
			if (inRange) {
				nearbyBeds++;
			}
		}

		String filterLabel = filter == null ? I18n.get("vld.config.filter_all") : WorkstationIndex.professionName(filter);
		int finalConfirmed = confirmed;
		int finalProbable = probable;
		int finalUnboundVillagers = unboundVillagers;
		int finalVillagersTotal = villagersTotal;
		int finalStations = stations.size();
		int finalStationsUnlinked = stationsUnlinked;
		int finalConflicts = conflicts;
		int finalNearbyBeds = nearbyBeds;
		src.sendSuccess(() -> Component.translatable(
			"vld.cmd.stats",
			cfg.nearbyRadius,
			finalVillagersTotal,
			finalConfirmed,
			finalProbable,
			finalUnboundVillagers,
			finalStations,
			finalStationsUnlinked,
			finalConflicts,
			finalNearbyBeds,
			filterLabel
		), false);
		return 1;
	}

	private static CompletableFuture<Suggestions> suggestProfessions(SuggestionsBuilder builder) {
		String remaining = builder.getRemaining().toLowerCase(Locale.ROOT);
		for (String option : FILTER_SUGGESTIONS) {
			if (option.startsWith(remaining)) {
				builder.suggest(option);
			}
		}
		return builder.buildFuture();
	}

	private static int executeFilter(CommandSourceStack src, ModConfig cfg, String raw) {
		String arg = raw.toLowerCase(Locale.ROOT);
		if ("all".equals(arg)) {
			cfg.professionFilter = null;
			src.sendSuccess(() -> Component.translatable("vld.cmd.filter_reset"), false);
			return 1;
		}
		for (ResourceKey<VillagerProfession> key : WorkstationIndex.PROFESSION_BLOCKS.keySet()) {
			if (key.identifier().getPath().equals(arg)) {
				cfg.professionFilter = key;
				src.sendSuccess(() -> Component.translatable("vld.cmd.filter_set", WorkstationIndex.professionName(key)), false);
				return 1;
			}
		}
		src.sendFailure(Component.translatable("vld.cmd.filter_unknown", raw));
		return 0;
	}
}
