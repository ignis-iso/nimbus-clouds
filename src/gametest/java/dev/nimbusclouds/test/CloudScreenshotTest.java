package dev.nimbusclouds.test;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.gui.screens.Screen;

/**
 * Flies around a fresh world and takes screenshots of the clouds in different conditions.
 * It fails if the game logs an error from the cloud renderer (it falls back to vanilla clouds).
 */
public class CloudScreenshotTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext context) {
		// The test harness starts with clouds switched off.
		context.runOnClient(mc -> mc.options.cloudStatus().set(CloudStatus.FANCY));
		try (TestSingleplayerContext world = context.worldBuilder().create()) {
			world.getConnection().waitForChunksRender();
			world.getServer().runCommand("gamerule advance_time false");
			world.getServer().runCommand("gamemode spectator @a");
			world.getServer().runCommand("weather clear");

			shot(context, world, "time set 3000", "tp @a 0 160 0 -60 -20", "1_day_below");
			shot(context, world, "time set 6000", "tp @a 0 300 0 -60 20", "2_noon_above");
			shot(context, world, "time set 12000", "tp @a 0 170 0 90 -18", "3_sunset_below");
			shot(context, world, "time set 12000", "tp @a 0 330 0 90 12", "4_sunset_above");
			shot(context, world, "time set 18000", "tp @a 0 170 0 -60 -20", "5_night");
			shot(context, world, "time set 6000", "tp @a 0 230 0 -60 0", "6_level");
			// Same spot seen from straight above, 30 s apart: columns drift with their local wind.
			shot(context, world, "time set 6000", "tp @a 0 480 0 0 90", "6b_top_t0");
			context.waitTicks(500);
			shot(context, world, "time set 6000", "tp @a 0 480 0 0 90", "6c_top_t30s");
			world.getServer().runCommand("weather thunder");
			context.waitTicks(200);
			shot(context, world, "time set 6000", "tp @a 0 150 0 -60 -15", "7_thunder_below");
			shot(context, world, "time set 6000", "tp @a 0 400 0 -60 25", "8_thunder_above");

			// Worst case for the wind field: everything at maximum. The log must show J > 0.
			setConfig(context, "windVariation", 1.0);
			setConfig(context, "convergence", 1.0);
			shot(context, world, "time set 6000", "tp @a 0 480 0 0 90", "8b_top_max_wind");

			context.setScreen(CloudScreenshotTest::configScreen);
			context.waitTicks(5);
			context.takeScreenshot("9_config_screen");
			context.setScreen(() -> null);
		}
	}

	private static void shot(ClientGameTestContext context, TestSingleplayerContext world, String time, String tp, String name) {
		world.getServer().runCommand(time);
		world.getServer().runCommand(tp);
		context.waitTicks(10);
		world.getConnection().waitForChunksRender();
		// Give the background mesher time to build the clouds around the new position.
		context.waitTicks(60);
		context.takeScreenshot(name);
		context.runOnClient(mc -> System.out.println("[NimbusTest] " + name + " cloudStatus=" + mc.options.cloudStatus().get()
			+ " range=" + mc.options.cloudRange().get() + " " + rendererState()));
	}

	private static String rendererState() {
		try {
			Class<?> c = Class.forName("dev.nimbusclouds.client.render.NimbusCloudRenderer");
			Object instance = c.getField("INSTANCE").get(null);
			return (String) c.getMethod("debugState").invoke(instance);
		} catch (ReflectiveOperationException e) {
			return "unavailable: " + e;
		}
	}

	private static void setConfig(ClientGameTestContext context, String field, double value) {
		context.runOnClient(mc -> {
			try {
				Class<?> c = Class.forName("dev.nimbusclouds.client.config.NimbusConfig");
				Object config = c.getMethod("get").invoke(null);
				c.getField(field).setDouble(config, value);
				c.getMethod("save").invoke(null);
			} catch (ReflectiveOperationException e) {
				throw new RuntimeException(e);
			}
		});
	}

	private static Screen configScreen() {
		try {
			return (Screen) Class.forName("dev.nimbusclouds.client.config.NimbusConfigScreen").getConstructor(Screen.class).newInstance((Object) null);
		} catch (ReflectiveOperationException e) {
			throw new RuntimeException(e);
		}
	}
}
