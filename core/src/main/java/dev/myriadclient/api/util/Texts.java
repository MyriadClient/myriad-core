package dev.myriadclient.api.util;

import dev.myriadclient.api.Myriad;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.TextColor;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import org.jetbrains.annotations.ApiStatus;
import org.jspecify.annotations.Nullable;

import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * Chat text that does something: run a Myriad command on click, fill the chat box, copy a value, show a tooltip.
 * Build messages from these and send them with {@code Myriad.chat(Component)} or a command's {@code info(Component)}.
 *
 * <pre>{@code
 * info(Component.literal("Saved Home ").append(Texts.command("[remove]", "waypoint remove Home")));
 * }</pre>
 *
 * Every method returns a new {@link MutableComponent}, so more text and styles can be appended to it.
 */
public final class Texts {
	private Texts() {
	}

	/**
	 * A secret made fresh each time the game starts, carried by every link {@link #command} makes. A clicked command runs
	 * only with it: a server's chat or a written book can show text styled like Myriad's, but it can't know the secret,
	 * so its links never run Myriad commands.
	 */
	private static final String CLICK_SECRET = secret();
	private static final String CLICK_MARK = "#myriad:";

	private static String secret() {
		byte[] b = new byte[16];
		new SecureRandom().nextBytes(b);
		return HexFormat.of().formatHex(b);
	}

	/** {@code label}, which runs the Myriad command {@code command} (without the prefix) when clicked. */
	public static MutableComponent command(String label, String command) {
		String full = Myriad.config().commandPrefix() + command;
		return Component.literal(label).withStyle(s -> s.withColor(ChatFormatting.AQUA)
			.withClickEvent(new ClickEvent.RunCommand(CLICK_MARK + CLICK_SECRET + " " + full))
			.withHoverEvent(new HoverEvent.ShowText(Component.literal(full).withStyle(ChatFormatting.GRAY))));
	}

	/**
	 * The Myriad command a clicked link runs (with its prefix), when the link is one {@link #command} made in this run of
	 * the game; null for any other (a server's, a book's, an old run's). For core's click handling.
	 */
	@ApiStatus.Internal
	public static @Nullable String clickedCommand(String clicked) {
		String head = CLICK_MARK + CLICK_SECRET + " ";
		return clicked.startsWith(head) ? clicked.substring(head.length()) : null;
	}

	/** Whether a clicked command claims to be one of Myriad's links ({@link #command}), the secret right or not. */
	@ApiStatus.Internal
	public static boolean looksLikeMyriadClick(String clicked) {
		return clicked.startsWith(CLICK_MARK);
	}

	/** {@code label}, which puts {@code command} (without the prefix) in the chat box to finish typing. */
	public static MutableComponent suggest(String label, String command) {
		String full = Myriad.config().commandPrefix() + command;
		return Component.literal(label).withStyle(s -> s.withColor(ChatFormatting.AQUA)
			.withClickEvent(new ClickEvent.SuggestCommand(full))
			.withHoverEvent(new HoverEvent.ShowText(Component.literal("Click to edit").withStyle(ChatFormatting.GRAY))));
	}

	/** {@code label}, which copies {@code value} to the clipboard when clicked. */
	public static MutableComponent copy(String label, String value) {
		return Component.literal(label).withStyle(s -> s.withClickEvent(new ClickEvent.CopyToClipboard(value))
			.withHoverEvent(new HoverEvent.ShowText(Component.literal("Click to copy").withStyle(ChatFormatting.GRAY))));
	}

	/**
	 * "x y z" in grey, copied when clicked. Coordinates in chat end up in screenshots and recordings: show them only
	 * where the player asked for them (a command's own answer), never in automatic messages.
	 */
	public static MutableComponent coords(BlockPos pos) {
		String c = Format.coords(pos);
		return copy(c, c).withStyle(ChatFormatting.GRAY);
	}

	/** A copy of {@code text} that shows {@code tooltip} on hover; {@code text} itself isn't changed. */
	public static MutableComponent hover(Component text, Component tooltip) {
		return text.copy().withStyle(s -> s.withHoverEvent(new HoverEvent.ShowText(tooltip)));
	}

	/** The item's name, showing its full tooltip on hover. */
	public static MutableComponent item(ItemStack stack) {
		return stack.getHoverName().copy().withStyle(s -> s.withHoverEvent(new HoverEvent.ShowItem(ItemStackTemplate.fromStack(stack))));
	}

	/**
	 * {@code text} in an ARGB colour (e.g. a theme colour: {@code Myriad.ui().theme().accent.argb()}); chat has no
	 * transparency, so the alpha is dropped.
	 */
	public static MutableComponent colored(String text, int argb) {
		return Component.literal(text).withStyle(s -> s.withColor(TextColor.fromRgb(argb & 0xFFFFFF)));
	}
}
