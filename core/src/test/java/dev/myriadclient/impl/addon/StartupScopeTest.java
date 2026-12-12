package dev.myriadclient.impl.addon;

import dev.myriadclient.api.event.Subscribe;
import dev.myriadclient.impl.event.MyriadEventBus;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class StartupScopeTest {
	@Test
	void failureRemovesOnlyTheSubscriptionsCreatedByThisAddon() {
		var bus = new MyriadEventBus();
		var scope = new StartupScope();
		List<String> calls = new ArrayList<>();
		var listener = new Object() {
			@Subscribe void event(String message) { calls.add(message); }
		};
		bus.listen(String.class, s -> calls.add("original"));
		scope.run(() -> {
			bus.subscribe(listener);
			bus.listen(String.class, calls::add);
			scope.add(() -> calls.add("first"));
		});
		assertThrows(IllegalStateException.class, () -> scope.run(() -> {
			scope.add(() -> calls.add("last"));
			throw new IllegalStateException();
		}));
		assertNull(StartupScope.current());
		scope.rollback();
		bus.post("after");
		assertEquals(List.of("last", "first", "original"), calls);
	}
}
