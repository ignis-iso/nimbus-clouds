package dev.nimbusclouds.client.config;

import dev.nimbusclouds.client.compat.DistantHorizonsCompat;
import dev.nimbusclouds.client.compat.IrisCompat;
import dev.nimbusclouds.client.compat.VoxyCompat;
import java.util.ArrayList;
import java.util.List;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleFunction;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

/** In-game settings screen, opened from Mod Menu or with the /nimbusclouds command. */
public final class NimbusConfigScreen extends Screen {
	private static final int ROW_HEIGHT = 22;
	private static final int TOP = 30;
	private static final int COLUMN_WIDTH = 155;
	private final @Nullable Screen parent;
	private final List<AbstractWidget> options = new ArrayList<>();
	private int top = TOP;
	private int rowHeight = ROW_HEIGHT;
	private int limit;
	private int scroll;

	public NimbusConfigScreen(@Nullable Screen parent) {
		super(Component.translatable("nimbusclouds.config.title"));
		this.parent = parent;
	}

	@Override
	protected void init() {
		NimbusConfig c = NimbusConfig.get();
		this.options.clear();

		this.add(toggle("enabled", c.enabled, v -> c.enabled = v));
		this.add(toggle("sunLighting", c.sunLighting, v -> c.sunLighting = v));
		this.add(slider("coverage", 0.0, 1.0, c.coverage, v -> c.coverage = v, NimbusConfigScreen::percent));
		this.add(slider("thickness", 16, 160, c.thickness, v -> c.thickness = (int) Math.round(v), NimbusConfigScreen::blocks));
		this.add(slider("heightOffset", -128, 256, c.heightOffset, v -> c.heightOffset = (int) Math.round(v), NimbusConfigScreen::signedBlocks));
		this.add(slider("minHeight", 0, 448, c.minHeight, v -> c.minHeight = v < 16 ? 0 : (int) (Math.round(v / 8.0) * 8), NimbusConfigScreen::minHeight));
		this.add(slider("maxDistance", 256, 4096, c.maxDistance, v -> c.maxDistance = (int) (Math.round(v / 64.0) * 64), NimbusConfigScreen::blocks));
		this.add(slider("farDistance", 0, 16384, c.farDistance, v -> c.farDistance = v < 1024 ? 0 : (int) (Math.round(v / 512.0) * 512), NimbusConfigScreen::farDistance));
		this.add(slider("cellWidth", 2, 16, c.cellWidth, v -> c.cellWidth = (int) Math.round(v), NimbusConfigScreen::blocks));
		this.add(slider("cellHeight", 2, 8, c.cellHeight, v -> c.cellHeight = (int) Math.round(v), NimbusConfigScreen::blocks));
		this.add(slider("windSpeed", 0.0, 10.0, c.windSpeed, v -> c.windSpeed = Math.round(v * 10.0) / 10.0, v -> Component.literal(String.format("%.1f m/s", v))));
		this.add(slider("windDirection", 0.0, 359.0, c.windDirection, v -> c.windDirection = Math.round(v), v -> Component.literal(Math.round(v) + "°")));
		this.add(slider("windVariation", 0.0, 1.0, c.windVariation, v -> c.windVariation = Math.round(v * 20.0) / 20.0, NimbusConfigScreen::percent));
		this.add(slider("convergence", 0.0, 1.0, c.convergence, v -> c.convergence = Math.round(v * 20.0) / 20.0, NimbusConfigScreen::percent));
		this.add(slider("evolutionSpeed", 0.0, 5.0, c.evolutionSpeed, v -> c.evolutionSpeed = Math.round(v * 10.0) / 10.0, v -> Component.literal(String.format("%.1f×", v))));
		this.add(slider("opacity", 0.2, 1.0, c.opacity, v -> c.opacity = v, NimbusConfigScreen::percent));
		this.add(toggle("storms", c.storms, v -> c.storms = v));
		this.add(slider("stormFrequency", 0.0, 1.0, c.stormFrequency, v -> c.stormFrequency = v, NimbusConfigScreen::percent));
		this.add(toggle("terrainInteraction", c.terrainInteraction, v -> c.terrainInteraction = v));
		this.add(slider("dryBiomes", 0.0, 1.0, c.dryBiomes, v -> c.dryBiomes = Math.round(v * 20.0) / 20.0, NimbusConfigScreen::percent));
		this.add(slider("midClouds", 0.0, 1.0, c.midClouds, v -> c.midClouds = Math.round(v * 20.0) / 20.0, NimbusConfigScreen::percent));
		this.add(slider("highClouds", 0.0, 1.0, c.highClouds, v -> c.highClouds = Math.round(v * 20.0) / 20.0, NimbusConfigScreen::percent));
		this.add(toggle("stratosphericClouds", c.stratosphericClouds, v -> c.stratosphericClouds = v));
		this.add(toggle("giantStorms", c.giantStorms, v -> c.giantStorms = v));
		this.add(toggle("distantRain", c.distantRain, v -> c.distantRain = v));
		this.add(toggle("cloudShade", c.cloudShade, v -> c.cloudShade = v));
		this.add(toggle("cloudShadows", c.cloudShadows, v -> c.cloudShadows = v));
		this.add(toggle("localWeather", c.localWeather, v -> c.localWeather = v));
		this.add(toggle("rainLevels", c.rainLevels, v -> c.rainLevels = v));
		this.add(toggle("smoothWeather", c.smoothWeather, v -> c.smoothWeather = v));
		this.add(slider("overcastDays", 0.0, 1.0, c.overcastDays, v -> c.overcastDays = Math.round(v * 20.0) / 20.0, NimbusConfigScreen::percent));
		this.add(toggle("lightning", c.lightning, v -> c.lightning = v));
		this.add(toggle("thunderDelay", c.thunderDelay, v -> c.thunderDelay = v));
		this.add(toggle("distantRainSound", c.distantRainSound, v -> c.distantRainSound = v));
		this.add(toggle("shaderPackClouds", c.shaderPackClouds, v -> c.shaderPackClouds = v));
		// Volumetric fog.
		this.add(toggle("volumetricFog", c.volumetricFog, v -> c.volumetricFog = v));
		this.add(slider("fogIntensity", 0.0, 2.0, c.fogIntensity, v -> c.fogIntensity = Math.round(v * 20.0) / 20.0, NimbusConfigScreen::percent));

		int bottom = this.height - 28;
		this.layoutOptions(bottom - 4);
		this.addRenderableWidget(Button.builder(Component.translatable("nimbusclouds.config.reset"), b -> {
			NimbusConfig.resetToDefaults();
			this.rebuildWidgets();
		}).bounds(this.width / 2 - COLUMN_WIDTH - 5, bottom, COLUMN_WIDTH, 20).build());
		this.addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> this.onClose())
			.bounds(this.width / 2 + 5, bottom, COLUMN_WIDTH, 20).build());
	}

	private void add(AbstractWidget widget) {
		this.options.add(widget);
		this.addRenderableWidget(widget);
	}

	/**
	 * Two columns; rows tighten (down to slightly shorter widgets) when the window is small, and when
	 * even that does not fit, the list scrolls with the mouse wheel and rows outside it are hidden.
	 */
	private void layoutOptions(int limit) {
		this.limit = limit;
		int rows = (this.options.size() + 1) / 2;
		int rowHeight = ROW_HEIGHT;
		this.top = TOP;
		if (this.top + rows * rowHeight > limit) {
			this.top = TOP - 8;
			rowHeight = Math.max(18, Math.min(ROW_HEIGHT, (limit - this.top) / rows));
		}

		this.rowHeight = rowHeight;
		int maxScroll = Math.max(0, this.top + rows * rowHeight - 2 - limit);
		this.scroll = Math.max(0, Math.min(maxScroll, this.scroll));
		int widgetHeight = Math.min(20, rowHeight - 2);
		for (int i = 0; i < this.options.size(); i++) {
			AbstractWidget widget = this.options.get(i);
			int y = this.top + i / 2 * rowHeight - this.scroll;
			widget.setX(this.width / 2 - COLUMN_WIDTH - 5 + i % 2 * (COLUMN_WIDTH + 10));
			widget.setY(y);
			widget.setWidth(COLUMN_WIDTH);
			widget.setHeight(widgetHeight);
			widget.visible = y >= this.top && y + widgetHeight <= limit;
		}
	}

	@Override
	public boolean mouseScrolled(final double x, final double y, final double scrollX, final double scrollY) {
		int before = this.scroll;
		this.scroll -= (int) Math.round(scrollY * this.rowHeight);
		this.layoutOptions(this.limit);
		return this.scroll != before || super.mouseScrolled(x, y, scrollX, scrollY);
	}

	private static Component label(String key) {
		return Component.translatable("nimbusclouds.config." + key);
	}

	private static CycleButton<Boolean> toggle(String key, boolean value, BooleanSetter setter) {
		return CycleButton.onOffBuilder(value).create(label(key), (button, v) -> {
			setter.set(v);
			NimbusConfig.save();
		});
	}

	private static AbstractWidget slider(String key, double min, double max, double value, DoubleConsumer setter, DoubleFunction<Component> format) {
		return new Slider(label(key), min, max, value, setter, format);
	}

	private static Component percent(double v) {
		return Component.literal(Math.round(v * 100.0) + "%");
	}

	private static Component blocks(double v) {
		return Component.translatable("nimbusclouds.config.blocks", Math.round(v));
	}

	private static Component farDistance(double v) {
		if (v < 1024) {
			return Component.translatable("nimbusclouds.config.farDistance.off");
		}

		if (DistantHorizonsCompat.renderDistanceBlocks() > 0 || VoxyCompat.renderDistanceBlocks() > 0) {
			return Component.translatable("nimbusclouds.config.farDistance.auto");
		}

		return blocks(Math.round(v / 512.0) * 512);
	}

	private static Component minHeight(double v) {
		if (v < 16) {
			return Component.translatable("nimbusclouds.config.minHeight.off");
		}

		return Component.translatable("nimbusclouds.config.minHeight.y", Math.round(v / 8.0) * 8);
	}

	private static Component signedBlocks(double v) {
		long r = Math.round(v);
		return Component.translatable("nimbusclouds.config.blocks", (r > 0 ? "+" : "") + r);
	}

	@Override
	public void extractRenderState(final GuiGraphicsExtractor graphics, final int mouseX, final int mouseY, final float a) {
		super.extractRenderState(graphics, mouseX, mouseY, a);
		graphics.centeredText(this.font, this.title, this.width / 2, this.top - 18, 0xFFFFFFFF);
		if (IrisCompat.shaderPackInUse()) {
			String key = NimbusConfig.get().shaderPackClouds ? "nimbusclouds.config.shaderPackOverlay" : "nimbusclouds.config.shaderPackActive";
			graphics.centeredText(this.font, Component.translatable(key), this.width / 2, this.height - 40, 0xFFFFCC66);
		}
	}

	@Override
	public void onClose() {
		NimbusConfig.save();
		this.minecraft.gui.setScreen(this.parent);
	}

	@FunctionalInterface
	private interface BooleanSetter {
		void set(boolean value);
	}

	private static final class Slider extends AbstractSliderButton {
		private final Component name;
		private final double min;
		private final double max;
		private final DoubleConsumer setter;
		private final DoubleFunction<Component> format;

		Slider(Component name, double min, double max, double value, DoubleConsumer setter, DoubleFunction<Component> format) {
			super(0, 0, COLUMN_WIDTH, 20, Component.empty(), (value - min) / (max - min));
			this.name = name;
			this.min = min;
			this.max = max;
			this.setter = setter;
			this.format = format;
			this.updateMessage();
		}

		private double current() {
			return this.min + this.value * (this.max - this.min);
		}

		@Override
		protected void updateMessage() {
			this.setMessage(Component.empty().append(this.name).append(": ").append(this.format.apply(this.current())));
		}

		@Override
		protected void applyValue() {
			this.setter.accept(this.current());
			// Saving bumps the config revision, which makes the renderer rebuild the clouds.
			NimbusConfig.save();
		}
	}
}
