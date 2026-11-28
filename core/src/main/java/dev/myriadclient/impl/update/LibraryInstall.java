package dev.myriadclient.impl.update;

import com.google.gson.JsonObject;
import net.fabricmc.loader.api.Version;

import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/**
 * Installing an addon from the Myriad Library: the same checks as installing from a link ({@link LinkInstall}), but
 * trust comes from the Library rather than from the first key seen. The release's Library signature was checked with
 * the index; here the jar must be exactly the one signed (its size and SHA-256), be the listed addon (its id and what it
 * provides), and carry its developer's signature by a key both the listing and the jar itself name, so its later updates
 * stay with that developer.
 */
final class LibraryInstall {
	private LibraryInstall() {
	}

	static CompletableFuture<LinkInstall.Offer> look(LibraryIndex.Index index, LibraryIndex.Entry entry, LibraryIndex.Offered offered, Version minecraft,
		Version core, Set<String> myriadIds, Predicate<String> installed, Path mods, @Nullable String session) {
		if (index.stale()) return CompletableFuture.failedFuture(new IOException("the Library's information is out of date; try again in a moment"));
		LibraryStatements.Version v = offered.version();
		URI url = URI.create(offered.url());
		if (entry.invite() && session == null) return CompletableFuture.failedFuture(new IOException("it's invite-only: sign in with Minecraft and redeem your code first"));
		// An invite-only jar comes from Myriad's API sealed for this player, with the session (sent to the API's own
		// address only), and is opened in memory: what's checked below is the jar itself, what's kept is the sealed copy.
		if (entry.invite()) {
			return PrivateInstall.fetch(v.id(), v.version(), v.size(), v.sha256(), session, LibraryClient.roots())
				.thenApply(got -> offer(entry, offered, got.jar(), got.kept(), minecraft, core, myriadIds, installed, mods));
		}
		return Fetch.bytes(url, v.size(), null, "application/octet-stream").thenApply(jar -> offer(entry, offered, jar, null, minecraft, core, myriadIds, installed, mods));
	}

	/** Every check a Library jar passes before it's offered; {@code kept}: its sealed form, when it's invite-only. */
	static LinkInstall.Offer offer(LibraryIndex.Entry entry, LibraryIndex.Offered offered, byte[] jar, LinkInstall.@Nullable Kept kept, Version minecraft, Version core,
		Set<String> myriadIds, Predicate<String> installed, Path mods) {
		LibraryStatements.Version v = offered.version();
		String why = JarCheck.verifyDownload(jar, v.size(), v.sha256());
		if (why != null) throw LinkInstall.fail(why);
		JsonObject meta = LinkInstall.modJson(jar);
		String id = LinkInstall.string(meta, "id"), name = LinkInstall.string(meta, "name");
		if (!id.equals(entry.listing().id()) || !id.equals(v.id())) throw LinkInstall.fail("the jar isn't the listed addon");
		if (!LinkInstall.isMyriadAddon(meta)) throw LinkInstall.fail(id + " isn't a Myriad addon");
		if (installed.test(id)) throw LinkInstall.fail(id + " is already installed");
		Set<String> provides = new LinkedHashSet<>();
		JarCheck.provided(meta, provides);
		provides.remove(id); // provided() counts the mod's own id too; a listing names only the others
		if (!new TreeSet<>(provides).equals(new TreeSet<>(entry.listing().provides()))) throw LinkInstall.fail("the jar provides something its listing doesn't say");
		for (String p : provides) if (installed.test(p)) throw LinkInstall.fail("it would stand in for " + p + ", which you already have");
		JarCheck.Checked checked = JarCheck.check(jar, id, v.version(), minecraft, core, myriadIds);
		if (checked.problem() != null) throw LinkInstall.fail(checked.problem());
		List<DevKey> keys = new ArrayList<>(entry.listing().keys());
		keys.retainAll(checked.keys());
		DevKey signer = SignatureCheck.signerByLabel(ReleaseStatement.of(id, v.version(), jar, JarCheck.sha256(jar)).bytes(), offered.developer(), keys);
		if (signer == null) throw LinkInstall.fail("it isn't signed by a developer key both its listing and its jar name");
		String fileName = fileName(entry, offered);
		// An invite-only addon is never a file in mods: only one that will be is held to the folder's rules.
		if (kept == null) {
			if (Names.fileIn(mods, fileName) == null) throw LinkInstall.fail("its file name is odd");
			if (Files.exists(mods.resolve(fileName))) throw LinkInstall.fail("a file named " + fileName + " is already in mods");
		}
		String shownName = LibraryIndex.clean(name, 64);
		return new LinkInstall.Offer(id, name.equals("unknown") || shownName.isEmpty() ? entry.name() : shownName, v.version(), "the Myriad Library", signer.id(), fileName, jar, null,
			entry.verified() ? LinkInstall.Library.VERIFIED : LinkInstall.Library.REVIEWED, kept);
	}

	/** The jar's file name: the release asset's, or for an invite-only release (whose address names no file) id-version.jar. */
	static String fileName(LibraryIndex.Entry entry, LibraryIndex.Offered o) {
		if (entry.invite()) return entry.listing().id() + "-" + o.version().version() + ".jar";
		String path = URI.create(o.url()).getPath();
		return path.substring(path.lastIndexOf('/') + 1);
	}

	/** The newest of {@code entry}'s releases that works on {@code minecraft} (by its listed range), or null. */
	static LibraryIndex.Offered forMinecraft(LibraryIndex.Entry entry, Version minecraft) {
		for (LibraryIndex.Offered o : entry.versions()) {
			Releases.Release r = new Releases.Release(o.version().version(), null, null, o.minecraft());
			if (r.worksOn(minecraft)) return o;
		}
		return null;
	}

	/** {@code entry}'s releases as ordinary releases, for the update check: no {@code .sig}, the developer's signatures carried. */
	static List<Releases.Release> releases(LibraryIndex.Entry entry) {
		List<Releases.Release> out = new ArrayList<>();
		for (LibraryIndex.Offered o : entry.versions()) {
			String file = fileName(entry, o);
			out.add(new Releases.Release(o.version().version(), null, new Releases.Asset(file, o.url(), o.version().size(), o.version().sha256(), o.developer(), null), o.minecraft()));
		}
		return out;
	}
}
