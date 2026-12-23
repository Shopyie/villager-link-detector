package com.villagerlinkdetector;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleFunction;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.npc.villager.VillagerProfession;

public final class ConfigScreen extends Screen {
	private static final List<ResourceKey<VillagerProfession>> FILTER_OPTIONS;

	static {
		List<ResourceKey<VillagerProfession>> list = new ArrayList<>();
		list.add(null);
		WorkstationIndex.PROFESSION_BLOCKS.keySet().stream()
			.sorted(Comparator.comparing(k -> k.identifier().getPath()))
			.forEach(list::add);
		FILTER_OPTIONS = List.copyOf(list);
	}

	private final Screen parent;
	private final ModConfig cfg;

	public ConfigScreen(Screen parent, ModConfig cfg) {
		super(Component.translatable("vld.config.title"));
		this.parent = parent;
		this.cfg = cfg;
	}

	@Override
	protected void init() {
		int colW = 152;
		int gap = 8;
		int rowH = 24;
		int x1 = this.width / 2 - colW - gap / 2;
		int x2 = this.width / 2 + gap / 2;
		int y = 38;

		addRenderableWidget(Button.builder(toggleText("vld.config.workstations", cfg.showWorkstations), b -> {
			cfg.showWorkstations = !cfg.showWorkstations;
			b.setMessage(toggleText("vld.config.workstations", cfg.showWorkstations));
		}).bounds(x1, y, colW, 20).build());

		addRenderableWidget(Button.builder(toggleText("vld.config.beds", cfg.showBeds), b -> {
			cfg.showBeds = !cfg.showBeds;
			b.setMessage(toggleText("vld.config.beds", cfg.showBeds));
		}).bounds(x2, y, colW, 20).build());

		y += rowH;
		addRenderableWidget(Button.builder(toggleText("vld.config.hijack", cfg.showHijackAlerts), b -> {
			cfg.showHijackAlerts = !cfg.showHijackAlerts;
			b.setMessage(toggleText("vld.config.hijack", cfg.showHijackAlerts));
		}).bounds(x1, y, colW, 20).build());

		addRenderableWidget(Button.builder(hudText(), b -> {
			cfg.hudPosition = cfg.hudPosition.next();
			b.setMessage(hudText());
		}).bounds(x2, y, colW, 20).build());

		y += rowH;
		addRenderableWidget(Button.builder(toggleText("vld.config.sound_range", cfg.showSoundRange), b -> {
			cfg.showSoundRange = !cfg.showSoundRange;
			b.setMessage(toggleText("vld.config.sound_range", cfg.showSoundRange));
		}).bounds(x1, y, colW, 20).build());

		addRenderableWidget(Button.builder(toggleText("vld.config.scan_range", cfg.showScanRange), b -> {
			cfg.showScanRange = !cfg.showScanRange;
			b.setMessage(toggleText("vld.config.scan_range", cfg.showScanRange));
		}).bounds(x2, y, colW, 20).build());

		y += rowH;
		addRenderableWidget(new Slider(
			x1, y, colW, 20,
			(cfg.nearbyRadius - 16.0) / 112.0,
			t -> {
				int r = 16 + Math.round((float) (t * 28.0)) * 4;
				return Component.translatable("vld.config.radius", r);
			},
			t -> cfg.nearbyRadius = 16 + Math.round((float) (t * 28.0)) * 4
		));

		addRenderableWidget(new Slider(
			x2, y, colW, 20,
			(cfg.lineWidth - 1.0) / 4.0,
			t -> Component.translatable("vld.config.line_width", String.format(Locale.ROOT, "%.1f", 1.0 + t * 4.0)),
			t -> cfg.lineWidth = (float) (Math.round((1.0 + t * 4.0) * 10.0) / 10.0)
		));

		y += rowH;
		addRenderableWidget(new Slider(
			x1, y, colW, 20,
			(cfg.lineAlpha - 0.2) / 0.8,
			t -> Component.translatable("vld.config.line_alpha", Math.round((0.2 + t * 0.8) * 100.0)),
			t -> cfg.lineAlpha = (float) (0.2 + t * 0.8)
		));

		addRenderableWidget(Button.builder(filterText(), b -> {
			int idx = FILTER_OPTIONS.indexOf(cfg.professionFilter);
			cfg.professionFilter = FILTER_OPTIONS.get((idx + 1) % FILTER_OPTIONS.size());
			b.setMessage(filterText());
		}).bounds(x2, y, colW, 20).build());

		int bottomY = this.height - 28;
		addRenderableWidget(Button.builder(Component.translatable("vld.config.reset"), b -> {
			cfg.resetDefaults();
			this.rebuildWidgets();
		}).bounds(x1, bottomY, colW, 20).build());

		addRenderableWidget(Button.builder(Component.translatable("vld.config.done"), b -> this.onClose())
			.bounds(x2, bottomY, colW, 20)
			.build());
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float a) {
		super.extractRenderState(graphics, mouseX, mouseY, a);
		graphics.centeredText(this.font, this.title, this.width / 2, 16, 0xFFFFFFFF);
	}

	@Override
	public void onClose() {
		cfg.save();
		if (this.minecraft != null) {
			this.minecraft.gui.setScreen(this.parent);
		}
	}

	private Component hudText() {
		return Component.translatable("vld.config.hud", cfg.hudPosition.label());
	}

	private Component filterText() {
		String name = cfg.professionFilter == null
			? I18n.get("vld.config.filter_all")
			: WorkstationIndex.professionName(cfg.professionFilter);
		return Component.translatable("vld.config.filter", name);
	}

	private static Component toggleText(String labelKey, boolean on) {
		return Component.translatable(
			"vld.config.toggle",
			Component.translatable(labelKey),
			Component.translatable(on ? "vld.state.on" : "vld.state.off")
		);
	}

	private static final class Slider extends AbstractSliderButton {
		private final DoubleFunction<Component> labelFn;
		private final DoubleConsumer applyFn;

		Slider(int x, int y, int w, int h, double initialValue, DoubleFunction<Component> labelFn, DoubleConsumer applyFn) {
			super(x, y, w, h, labelFn.apply(initialValue), initialValue);
			this.labelFn = labelFn;
			this.applyFn = applyFn;
		}

		@Override
		protected void updateMessage() {
			this.setMessage(labelFn.apply(this.value));
		}

		@Override
		protected void applyValue() {
			applyFn.accept(this.value);
		}
	}
}
