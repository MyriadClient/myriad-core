package dev.myriadclient.impl.loader;

import net.fabricmc.loader.api.LanguageAdapter;
import net.fabricmc.loader.api.LanguageAdapterException;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.impl.FabricLoaderImpl;

/**
 * Where invite-only addons come in. Fabric makes every declared language adapter while it sets its mods up: after
 * the mods are on the class path, before it reads their entrypoints, access wideners and mixins. An addon added to
 * Fabric's mods at that moment ({@link MemoryAddons}) is set up by Fabric like one it found in the mods folder; any
 * later (a pre-launch entrypoint, say) and its mixins could silently miss classes other mods had already loaded.
 *
 * <p>It adapts no language: core declares it only to be made at that moment.
 */
public final class MemoryAdapter implements LanguageAdapter {
	public MemoryAdapter() {
		try {
			MemoryAddons.start(FabricLoaderImpl.INSTANCE);
		} catch (Throwable t) {
			// Nothing here may stop the game starting.
			System.err.println("[Myriad] invite-only addons weren't loaded: " + t);
		}
	}

	@Override
	public <T> T create(ModContainer mod, String value, Class<T> type) throws LanguageAdapterException {
		throw new LanguageAdapterException("myriad-memory isn't a language");
	}
}
