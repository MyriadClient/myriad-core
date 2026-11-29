package dev.myriadclient.impl.render;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import dev.myriadclient.impl.compat.IrisCompat;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.resources.Identifier;

import java.util.Optional;

/**
 * Myriad's render pipelines and the vertex format of the UI renderer. Registered with vanilla's static pipelines so
 * they compile with the shaders on every resource reload.
 */
public final class MyriadPipelines {
	/** One UI quad corner: see {@code shaders/core/ui.vsh}. Only Position is a vanilla attribute; the rest Myriad writes. */
	public static final VertexFormat UI_FORMAT = VertexFormat.builder(0)
		.addAttribute("Position", GpuFormat.RGB32_FLOAT)
		.addAttribute("Local", GpuFormat.RG32_FLOAT)
		.addAttribute("Size", GpuFormat.RG32_FLOAT)
		.addAttribute("Radii", GpuFormat.RGBA32_FLOAT)
		.addAttribute("Color1", GpuFormat.RGBA32_FLOAT)
		.addAttribute("Color2", GpuFormat.RGBA32_FLOAT)
		.addAttribute("Params", GpuFormat.RGBA32_FLOAT)
		.addAttribute("TexCoord", GpuFormat.RG32_FLOAT)
		.addAttribute("Clip", GpuFormat.RGBA32_FLOAT)
		.build();

	public static final RenderPipeline UI = RenderPipelines.register(RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
		.withLocation(id("pipeline/ui"))
		.withVertexShader(id("core/ui"))
		.withFragmentShader(id("core/ui"))
		.withBindGroupLayout(BindGroupLayouts.SAMPLER0_SAMPLER1)
		.withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA))
		.withVertexBinding(0, UI_FORMAT)
		.withPrimitiveTopology(PrimitiveTopology.QUADS)
		.withCull(false)
		.build());

	/**
	 * Vanilla's entity outline pipelines with the standard depth test, for the outline passes Myriad gives a depth buffer:
	 * highlights need the nearest silhouette per pixel and its depth (to tell what the world hides). Vanilla's own are left
	 * as vanilla builds them, without depth: another mod draws with them into a pass that has no depth attachment, and a
	 * depth-testing pipeline there crashes the Vulkan backend.
	 */
	public static final RenderPipeline OUTLINE_CULL_DEPTH = RenderPipelines.register(RenderPipeline.builder(RenderPipelines.OUTLINE_SNIPPET)
		.withLocation(id("pipeline/outline_cull_depth"))
		.withDepthStencilState(DepthStencilState.DEFAULT)
		.build());
	public static final RenderPipeline OUTLINE_NO_CULL_DEPTH = RenderPipelines.register(RenderPipeline.builder(RenderPipelines.OUTLINE_SNIPPET)
		.withLocation(id("pipeline/outline_no_cull_depth"))
		.withCull(false)
		.withDepthStencilState(DepthStencilState.DEFAULT)
		.build());
	/** How many of Myriad's depth-buffered outline passes are being drawn (render thread only). */
	private static int outlineDepthPasses;

	/** Runs {@code draw}, an outline pass into a target with a depth buffer, with the outline pipelines depth-tested. */
	public static void withOutlineDepth(Runnable draw) {
		outlineDepthPasses++;
		try {
			draw.run();
		} finally {
			outlineDepthPasses--;
		}
	}

	/** The pipeline to draw with in place of {@code pipeline}: the depth-tested outline one inside {@link #withOutlineDepth}. */
	public static RenderPipeline inPass(RenderPipeline pipeline) {
		if (outlineDepthPasses == 0) return pipeline;
		if (pipeline == RenderPipelines.OUTLINE_CULL) return OUTLINE_CULL_DEPTH;
		if (pipeline == RenderPipelines.OUTLINE_NO_CULL) return OUTLINE_NO_CULL_DEPTH;
		return pipeline;
	}

	private static final BindGroupLayout BLUR_LAYOUT = BindGroupLayout.builder()
		.withUniform("InSampler", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("BlurInfo", UniformType.UNIFORM_BUFFER)
		.build();

	public static final RenderPipeline BLUR_DOWN = RenderPipelines.register(blur("blur_down"));
	public static final RenderPipeline BLUR_UP = RenderPipelines.register(blur("blur_up"));

	// World shapes. Depth is reversed in 26.x (1 is near), so "in front" is GREATER_THAN_OR_EQUAL and a positive bias
	// pulls shapes towards the camera, keeping faces and edges that lie on a block face from z-fighting with it: what a
	// module or addon draws needs no nudging of its own. As much as vanilla gives its decals (block cracks).
	private static final DepthStencilState WORLD_DEPTH = new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false, 1f, 10f);
	private static final DepthStencilState THROUGH_WALLS = new DepthStencilState(CompareOp.ALWAYS_PASS, false);

	public static final RenderPipeline WORLD_QUADS = RenderPipelines.register(RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
		.withLocation(id("pipeline/world_quads")).withDepthStencilState(WORLD_DEPTH).build());
	public static final RenderPipeline WORLD_QUADS_XRAY = RenderPipelines.register(RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
		.withLocation(id("pipeline/world_quads_xray")).withDepthStencilState(THROUGH_WALLS).build());
	// Shape builders' faces (boxes): wound anticlockwise seen from outside, so the back ones are culled and a see-through
	// box shows one layer of fill, not its front and back faces stacked.
	public static final RenderPipeline WORLD_FACES = RenderPipelines.register(RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
		.withLocation(id("pipeline/world_faces")).withDepthStencilState(WORLD_DEPTH).withCull(true).build());
	public static final RenderPipeline WORLD_FACES_XRAY = RenderPipelines.register(RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
		.withLocation(id("pipeline/world_faces_xray")).withDepthStencilState(THROUGH_WALLS).withCull(true).build());
	public static final RenderPipeline WORLD_LINES = RenderPipelines.register(RenderPipeline.builder(RenderPipelines.LINES_SNIPPET)
		.withLocation(id("pipeline/world_lines")).withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT)).withDepthStencilState(WORLD_DEPTH).build());
	public static final RenderPipeline WORLD_LINES_XRAY = RenderPipelines.register(RenderPipeline.builder(RenderPipelines.LINES_SNIPPET)
		.withLocation(id("pipeline/world_lines_xray")).withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT)).withDepthStencilState(THROUGH_WALLS).build());

	// Retained meshes (WorldMesh, ChunkCache): the same shapes, but the vertex shaders add ModelOffset (the mesh origin
	// relative to the camera), so one GPU buffer is drawn frame after frame without being rebuilt. Their quads come from
	// a MeshBuilder, so they're faces too.
	public static final RenderPipeline MESH_QUADS = RenderPipelines.register(RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
		.withLocation(id("pipeline/mesh_quads")).withVertexShader(id("core/mesh_color")).withDepthStencilState(WORLD_DEPTH).withCull(true).build());
	public static final RenderPipeline MESH_QUADS_XRAY = RenderPipelines.register(RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
		.withLocation(id("pipeline/mesh_quads_xray")).withVertexShader(id("core/mesh_color")).withDepthStencilState(THROUGH_WALLS).withCull(true).build());
	public static final RenderPipeline MESH_LINES = RenderPipelines.register(RenderPipeline.builder(RenderPipelines.LINES_SNIPPET)
		.withLocation(id("pipeline/mesh_lines")).withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT)).withVertexShader(id("core/mesh_lines")).withDepthStencilState(WORLD_DEPTH).build());
	public static final RenderPipeline MESH_LINES_XRAY = RenderPipelines.register(RenderPipeline.builder(RenderPipelines.LINES_SNIPPET)
		.withLocation(id("pipeline/mesh_lines_xray")).withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT)).withVertexShader(id("core/mesh_lines")).withDepthStencilState(THROUGH_WALLS).build());

	// Entity models in a flat colour (Chams, ESP): submitted in the entity vertex format, the shader only reads position
	// and colour.
	public static final RenderPipeline MODEL_FILL = RenderPipelines.register(RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
		.withLocation(id("pipeline/model_fill")).withVertexBinding(0, DefaultVertexFormat.ENTITY)
		.withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false)).build());
	public static final RenderPipeline MODEL_FILL_XRAY = RenderPipelines.register(RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
		.withLocation(id("pipeline/model_fill_xray")).withVertexBinding(0, DefaultVertexFormat.ENTITY).withDepthStencilState(THROUGH_WALLS).build());

	// Highlights (see HighlightRenderer). Shapes draw their highlight id into a mask of their own, as glowing entities do
	// into vanilla's outline target, nearest first; the passes after read it back.
	public static final RenderPipeline HIGHLIGHT_SHAPES_PIPELINE = RenderPipelines.register(RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
		.withLocation(id("pipeline/highlight_shapes"))
		.withBindGroupLayout(BindGroupLayouts.PROJECTION)
		.withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
		.withVertexShader("core/position_color")
		.withFragmentShader("core/position_color")
		.withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR)
		.withPrimitiveTopology(PrimitiveTopology.QUADS)
		.withColorTargetState(ColorTargetState.DEFAULT)
		.withCull(false)
		.withDepthStencilState(DepthStencilState.DEFAULT)
		.build());
	private static final BindGroupLayout HIGHLIGHT_DATA = BindGroupLayout.builder()
		.withUniform("Highlights", UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_FLOAT)
		.build();
	// Retained meshes into the shapes mask: positions relative to the mesh origin (ModelOffset), the highlight id from
	// the colour modulator plus each vertex's palette index (highlight_mask.fsh).
	public static final RenderPipeline HIGHLIGHT_MESH = RenderPipelines.register(RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
		.withLocation(id("pipeline/highlight_mesh"))
		.withBindGroupLayout(BindGroupLayouts.PROJECTION)
		.withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
		.withBindGroupLayout(HIGHLIGHT_DATA)
		.withVertexShader(id("core/mesh_color"))
		.withFragmentShader(id("core/highlight_mask"))
		.withColorTargetState(ColorTargetState.DEFAULT)
		.withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR)
		.withPrimitiveTopology(PrimitiveTopology.QUADS)
		.withCull(false)
		.withDepthStencilState(DepthStencilState.DEFAULT)
		.build());
	public static final RenderPipeline HIGHLIGHT_RESOLVE = RenderPipelines.register(highlight("highlight_resolve",
		BindGroupLayout.builder().withUniform("Mask", UniformType.COMBINED_IMAGE_SAMPLER).withUniform("MaskDepth", UniformType.COMBINED_IMAGE_SAMPLER).withUniform("SceneDepth", UniformType.COMBINED_IMAGE_SAMPLER).build(), ColorTargetState.DEFAULT));
	public static final RenderPipeline HIGHLIGHT_SPREAD = RenderPipelines.register(highlight("highlight_spread",
		BindGroupLayout.builder().withUniform("InSampler", UniformType.COMBINED_IMAGE_SAMPLER).build(), new ColorTargetState(Optional.empty(), GpuFormat.RGBA16_UNORM, ColorTargetState.WRITE_ALL)));
	public static final RenderPipeline HIGHLIGHT_GLOW_ROW = RenderPipelines.register(highlight("highlight_glow_row",
		BindGroupLayout.builder().withUniform("InSampler", UniformType.COMBINED_IMAGE_SAMPLER).build(), new ColorTargetState(Optional.empty(), GpuFormat.RGBA16_UNORM, ColorTargetState.WRITE_ALL)));
	public static final RenderPipeline HIGHLIGHT_GLOW_COLUMN = RenderPipelines.register(highlight("highlight_glow_column",
		BindGroupLayout.builder().withUniform("InSampler", UniformType.COMBINED_IMAGE_SAMPLER).build(), new ColorTargetState(Optional.empty(), GpuFormat.RGBA16_UNORM, ColorTargetState.WRITE_ALL)));
	/** What's under a highlight, copied for a fill that reads the scene. */
	public static final RenderPipeline HIGHLIGHT_SCENE_COPY = RenderPipelines.register(highlight("highlight_scene_copy",
		BindGroupLayout.builder().withUniform("InSampler", UniformType.COMBINED_IMAGE_SAMPLER).build(), new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_ALL)));
	public static final RenderPipeline HIGHLIGHT_COMPOSITE = RenderPipelines.register(highlight("highlight_composite",
		BindGroupLayout.builder().withUniform("SpreadSampler", UniformType.COMBINED_IMAGE_SAMPLER).withUniform("GlowSampler", UniformType.COMBINED_IMAGE_SAMPLER).build(), new ColorTargetState(BlendFunction.TRANSLUCENT)));

	public static final RenderType QUADS = RenderType.create("myriad_quads", RenderSetup.builder(WORLD_QUADS).sortOnUpload().createRenderSetup());
	public static final RenderType QUADS_XRAY = RenderType.create("myriad_quads_xray", RenderSetup.builder(WORLD_QUADS_XRAY).sortOnUpload().createRenderSetup());
	public static final RenderType FACES = RenderType.create("myriad_faces", RenderSetup.builder(WORLD_FACES).sortOnUpload().createRenderSetup());
	public static final RenderType FACES_XRAY = RenderType.create("myriad_faces_xray", RenderSetup.builder(WORLD_FACES_XRAY).sortOnUpload().createRenderSetup());
	public static final RenderType LINES = RenderType.create("myriad_lines", RenderSetup.builder(WORLD_LINES).createRenderSetup());
	public static final RenderType LINES_XRAY = RenderType.create("myriad_lines_xray", RenderSetup.builder(WORLD_LINES_XRAY).createRenderSetup());
	public static final RenderType MODEL = RenderType.create("myriad_model_fill", RenderSetup.builder(MODEL_FILL).createRenderSetup());
	public static final RenderType MODEL_XRAY = RenderType.create("myriad_model_fill_xray", RenderSetup.builder(MODEL_FILL_XRAY).createRenderSetup());

	private MyriadPipelines() {
	}

	/** Loads the class, registering the pipelines; call before the first resource reload. */
	public static void init() {
		// Shapes and lines drawn in the world (Tracers, boxes) as a shader pack draws vanilla's.
		IrisCompat.assign(WORLD_LINES, "LINES");
		IrisCompat.assign(WORLD_LINES_XRAY, "LINES");
		IrisCompat.assign(WORLD_QUADS, "BASIC");
		IrisCompat.assign(WORLD_QUADS_XRAY, "BASIC");
		IrisCompat.assign(WORLD_FACES, "BASIC");
		IrisCompat.assign(WORLD_FACES_XRAY, "BASIC");
	}

	private static RenderPipeline blur(String name) {
		return RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
			.withLocation(id("pipeline/" + name))
			.withVertexShader(id("core/blur"))
			.withFragmentShader(id("core/" + name))
			.withBindGroupLayout(BLUR_LAYOUT)
			.withColorTargetState(new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_ALL))
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.build();
	}

	/**
	 * A background effect's pipeline (BackdropEffect): the UI's own (its quads and blending), with the effect's fragment
	 * shader, which includes myriad:effect.glsl.
	 */
	public static RenderPipeline uiEffect(int number, Identifier shader) {
		return RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
			.withLocation(id("pipeline/ui_effect_" + number))
			.withVertexShader(id("core/ui"))
			.withFragmentShader(shader)
			.withBindGroupLayout(BindGroupLayouts.SAMPLER0_SAMPLER1)
			.withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA))
			.withVertexBinding(0, UI_FORMAT)
			.withPrimitiveTopology(PrimitiveTopology.QUADS)
			.withCull(false)
			.build();
	}

	private static final BindGroupLayout EFFECT_FULL_LAYOUT = BindGroupLayout.builder()
		.withUniform("Sampler0", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("Sampler1", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("FxInfo", UniformType.UNIFORM_BUFFER)
		.build();

	/**
	 * A background effect over the whole screen as one background (a full-screen triangle, no blending), drawn once a
	 * frame to be blurred for frosted widgets (see UiRenderer); not registered, like {@link #uiEffect}.
	 */
	public static RenderPipeline uiEffectFull(int number, Identifier shader) {
		return RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
			.withLocation(id("pipeline/ui_effect_full_" + number))
			.withVertexShader(id("core/effect_full"))
			.withFragmentShader(shader)
			// effect.glsl then finds each pixel's own background among FxInfo's rectangles (see UiRenderer#drawEffectFrame).
			.withShaderDefine("MYRIAD_EFFECT_FULL")
			.withBindGroupLayout(EFFECT_FULL_LAYOUT)
			.withColorTargetState(new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_ALL))
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.build();
	}

	/**
	 * An addon's fill: the composite pass with its fragment shader, for highlights whose fill is {@code shaderId}. Not
	 * registered with the game's own pipelines, which must all compile for a resource reload to finish: a fill compiles
	 * the first time it's drawn instead (see HighlightPasses), so a broken one turns itself off rather than the game.
	 */
	public static RenderPipeline highlightFill(int shaderId, Identifier shader) {
		return RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
			.withLocation(id("pipeline/highlight_fill_" + shaderId))
			.withVertexShader(id("core/blur"))
			.withFragmentShader(shader)
			.withShaderDefine("MYRIAD_FILL_ID", shaderId)
			.withBindGroupLayout(BindGroupLayout.builder().withUniform("SpreadSampler", UniformType.COMBINED_IMAGE_SAMPLER).withUniform("GlowSampler", UniformType.COMBINED_IMAGE_SAMPLER).withUniform("MaskDepth", UniformType.COMBINED_IMAGE_SAMPLER)
				.withUniform("SceneColor", UniformType.COMBINED_IMAGE_SAMPLER).withUniform("SceneDepth", UniformType.COMBINED_IMAGE_SAMPLER).withUniform("FillOptions", UniformType.UNIFORM_BUFFER).build())
			.withBindGroupLayout(HIGHLIGHT_DATA)
			.withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.build();
	}

	/** A full-screen pass over a highlight mask (scissored to the highlights by the caller). */
	private static RenderPipeline highlight(String name, BindGroupLayout samplers, ColorTargetState target) {
		return RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
			.withLocation(id("pipeline/" + name))
			.withVertexShader(id("core/blur"))
			.withFragmentShader(id("core/" + name))
			.withBindGroupLayout(samplers)
			.withBindGroupLayout(HIGHLIGHT_DATA)
			.withColorTargetState(target)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.build();
	}

	private static Identifier id(String path) {
		return Identifier.fromNamespaceAndPath("myriad", path);
	}
}
