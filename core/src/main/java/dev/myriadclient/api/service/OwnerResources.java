package dev.myriadclient.api.service;

import dev.myriadclient.api.Myriad;
import org.jetbrains.annotations.ApiStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.function.Consumer;

/** Core's shared cleanup for service requests owned by either a module or a job. */
@ApiStatus.Internal
public final class OwnerResources {
	private static final Logger LOG = LoggerFactory.getLogger("Myriad/Resources");
	private static final List<Consumer<Object>> RELEASE = List.of(
		owner -> Myriad.tickSpeed().clear(owner),
		owner -> Myriad.breaking().cancel(owner),
		owner -> Myriad.building().stop(owner),
		owner -> Myriad.placement().cancel(owner),
		owner -> Myriad.inventory().release(owner),
		owner -> Myriad.inventory().giveBack(owner),
		owner -> Myriad.inventory().spare(owner, null),
		owner -> Myriad.inventory().unmask(owner)
	);

	private OwnerResources() {
	}

	/** Try every service even if one of them fails to clean up. */
	public static void release(Object owner) {
		for (int i = 0; i < RELEASE.size(); i++) {
			try {
				RELEASE.get(i).accept(owner);
			} catch (Throwable t) {
				LOG.error("Service cleanup failed for {}", owner, t);
			}
		}
	}
}
