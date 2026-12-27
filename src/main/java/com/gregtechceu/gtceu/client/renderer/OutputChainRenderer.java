package com.gregtechceu.gtceu.client.renderer;

import com.gregtechceu.gtceu.api.blockentity.PipeBlockEntity;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import com.gregtechceu.gtceu.common.blockentity.FluidPipeBlockEntity;
import com.gregtechceu.gtceu.common.blockentity.ItemPipeBlockEntity;
import com.gregtechceu.gtceu.common.data.GTItems;
import com.gregtechceu.gtceu.common.machine.trait.AutoOutputTrait;
import com.gregtechceu.gtceu.utils.BreadthFirstBlockSearch;
import com.gregtechceu.gtceu.utils.GTUtil;

import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.FastColor;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.*;

/**
 * Draws translucent arrows along an item/fluid auto-output chain.
 * Orange arrows are item outputs, blue arrows are fluid outputs. The overlay only exists while the player holds
 * the portable scanner.
 */
@OnlyIn(Dist.CLIENT)
public class OutputChainRenderer {

    public static final OutputChainRenderer INSTANCE = new OutputChainRenderer();

    private static final int MAX_BLOCKS = 256;

    private static final int ITEM_COLOR = FastColor.ARGB32.color(150, 255, 140, 0);
    private static final int FLUID_COLOR = FastColor.ARGB32.color(150, 64, 128, 255);

    // arrow dimensions in blocks, measured from the centre of the shared face along the arrow direction
    private static final float SHAFT_BACK = 0.28f;
    private static final float SHAFT_HALF_WIDTH = 0.05f;
    private static final float HEAD_START = 0.02f;
    private static final float HEAD_HALF_WIDTH = 0.15f;
    private static final float TIP = 0.32f;
    // item and fluid arrows offset
    private static final float SHARED_OFFSET = 0.09f;

    private @Nullable ResourceKey<Level> dimension;
    private List<Arrow> arrows = List.of();

    // length is the number of extra blocks a straight run covers past its first block
    private record Arrow(BlockPos pos, Direction dir, boolean fluid, float offset, int length, boolean startCorner,
                         boolean endBend) {}

    private record Outputs(@Nullable Direction item, @Nullable Direction fluid) {

        static final Outputs NONE = new Outputs(null, null);
    }

    /** Takes a snapshot of the chain, which stays as it is until the next scan. */
    public void setStart(@Nullable BlockPos pos) {
        Level level = Minecraft.getInstance().level;
        if (pos == null || level == null) {
            clear();
            return;
        }
        this.dimension = level.dimension();
        this.arrows = trace(level, pos);
    }

    public void clear() {
        this.dimension = null;
        this.arrows = List.of();
    }

    /** Called every client tick. Clears the overlay when the scanner is put away. */
    public void clientTick() {
        if (dimension == null) return;

        Minecraft mc = Minecraft.getInstance();
        Level level = mc.level;
        Player player = mc.player;
        if (level == null || player == null || !level.dimension().equals(dimension) || !isHoldingScanner(player)) {
            clear();
        }
    }

    public void draw(PoseStack poseStack, MultiBufferSource.BufferSource bufferSource, Camera camera) {
        if (arrows.isEmpty() || !camera.isInitialized() || GameRenderer.getPositionColorShader() == null) return;
        Vec3 cameraPos = camera.getPosition();

        RenderSystem.disableDepthTest();
        RenderSystem.enableBlend();
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        RenderSystem.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        RenderSystem.disableCull();

        poseStack.pushPose();
        poseStack.translate(-cameraPos.x, -cameraPos.y, -cameraPos.z);
        Matrix4f pose = poseStack.last().pose();
        VertexConsumer buffer = bufferSource.getBuffer(GTRenderTypes.blockHighlightQuads());
        for (Arrow arrow : arrows) {
            drawArrow(buffer, pose, arrow);
        }
        poseStack.popPose();
        bufferSource.endBatch();

        RenderSystem.enableCull();
        RenderSystem.enableDepthTest();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
    }

    // Tracing
    private static List<Arrow> trace(Level level, BlockPos start) {
        // the BFS only decides which machines and pipes belong to the chain, in both directions
        Set<BlockPos> blocks = BreadthFirstBlockSearch.conditionalBlockPosSearch(start,
                (parent, child) -> parent == null ? MetaMachine.getMachine(level, child) != null :
                        feeds(level, parent, child) || feeds(level, child, parent),
                MAX_BLOCKS, MAX_BLOCKS * 7);

        Map<BlockPos, Set<Direction>> items = edgesOf(level, blocks, false);
        Map<BlockPos, Set<Direction>> fluids = edgesOf(level, blocks, true);

        // separate the two colors if they use the same path anywhere
        boolean shared = items.entrySet().stream().anyMatch(
                entry -> entry.getValue().stream().anyMatch(dir -> hasEdge(fluids, entry.getKey(), dir)));
        float offset = shared ? SHARED_OFFSET : 0;

        List<Arrow> result = new ArrayList<>();
        addRuns(level, result, items, false, -offset);
        addRuns(level, result, fluids, true, offset);
        return result;
    }

    /** Every direction items or fluids move in, for each block of the chain. */
    private static Map<BlockPos, Set<Direction>> edgesOf(Level level, Set<BlockPos> blocks, boolean fluid) {
        Map<BlockPos, Set<Direction>> edges = new HashMap<>();
        for (BlockPos pos : blocks) {
            Direction dir = outputOf(level, pos, fluid);
            // an output is drawn when something on the other side accepts it, even if the chain ends there
            if (dir == null || level.isEmptyBlock(pos.relative(dir)) ||
                    !acceptsInput(level, pos.relative(dir), dir, fluid)) {
                continue;
            }
            addEdge(edges, pos, dir);
            if (isPipe(level, pos.relative(dir), fluid)) {
                tracePipes(level, blocks, edges, pos, pos.relative(dir), fluid);
            }
        }
        return edges;
    }

    /** Adds the paths leading from a source machine, through pipes, to every destination. */
    private static void tracePipes(Level level, Set<BlockPos> blocks, Map<BlockPos, Set<Direction>> edges,
                                   BlockPos source, BlockPos entry, boolean fluid) {
        Map<BlockPos, BlockPos> parents = new HashMap<>();
        Deque<BlockPos> queue = new ArrayDeque<>();
        parents.put(entry, source);
        queue.add(entry);

        while (!queue.isEmpty()) {
            BlockPos pos = queue.remove();
            for (Direction dir : GTUtil.DIRECTIONS) {
                if (!canPipeFlow(level, pos, dir, fluid)) continue;
                BlockPos next = pos.relative(dir);

                if (isPipe(level, next, fluid)) {
                    if (blocks.contains(next) && !parents.containsKey(next)) {
                        parents.put(next, pos);
                        queue.add(next);
                    }
                    continue;
                }
                if (next.equals(source) || level.getBlockEntity(next) == null) continue;

                addEdge(edges, pos, dir);
                // walk back to the entry pipe
                for (BlockPos child = pos; !child.equals(entry); child = parents.get(child)) {
                    addEdge(edges, parents.get(child), directionTo(parents.get(child), child));
                }
            }
        }
    }

    /** Merges outputs which continue in a straight line into one long arrow. */
    private static void addRuns(Level level, List<Arrow> result, Map<BlockPos, Set<Direction>> edges, boolean fluid,
                                float offset) {
        edges.forEach((pos, dirs) -> {
            for (Direction dir : dirs) {
                // only the first block of a run creates an arrow
                if (hasEdge(edges, pos.relative(dir.getOpposite()), dir)) continue;

                int length = 0;
                while (hasEdge(edges, pos.relative(dir, length + 1), dir)) {
                    length++;
                }

                // a run which turns inside a pipe is joined at the pipe's centre
                BlockPos end = pos.relative(dir, length + 1);
                boolean startBend = isPipe(level, pos, fluid);
                boolean endBend = isPipe(level, end, fluid) && edges.containsKey(end);
                result.add(new Arrow(pos, dir, fluid, offset, length, startBend, endBend));
            }
        });
    }

    private static void addEdge(Map<BlockPos, Set<Direction>> edges, BlockPos pos, Direction dir) {
        edges.computeIfAbsent(pos, $ -> EnumSet.noneOf(Direction.class)).add(dir);
    }

    private static boolean hasEdge(Map<BlockPos, Set<Direction>> edges, BlockPos pos, Direction dir) {
        return edges.getOrDefault(pos, Set.of()).contains(dir);
    }

    private static Direction directionTo(BlockPos from, BlockPos to) {
        return Direction.fromDelta(to.getX() - from.getX(), to.getY() - from.getY(), to.getZ() - from.getZ());
    }

    /** Whether items or fluids can move from one block straight into its neighbor. */
    private static boolean feeds(Level level, BlockPos from, BlockPos to) {
        Direction dir = directionTo(from, to);
        boolean toMachine = MetaMachine.getMachine(level, to) != null;
        for (boolean fluid : new boolean[] { false, true }) {
            if (!toMachine && !isPipe(level, to, fluid)) continue;
            if (outputOf(level, from, fluid) == dir && acceptsInput(level, to, dir, fluid)) return true;
            if (isPipe(level, from, fluid) && canPipeFlow(level, from, dir, fluid)) return true;
        }
        return false;
    }

    private static boolean isPipe(Level level, BlockPos pos, boolean fluid) {
        BlockEntity blockEntity = level.getBlockEntity(pos);
        return fluid ? blockEntity instanceof FluidPipeBlockEntity : blockEntity instanceof ItemPipeBlockEntity;
    }

    private static boolean canPipeFlow(Level level, BlockPos pos, Direction dir, boolean fluid) {
        return level.getBlockEntity(pos) instanceof PipeBlockEntity<?, ?> pipe && pipe.isConnected(dir) &&
                acceptsInput(level, pos.relative(dir), dir, fluid);
    }

    /** Whether the block at pos takes input from something moving in dir. */
    private static boolean acceptsInput(Level level, BlockPos pos, Direction dir, boolean fluid) {
        Direction side = dir.getOpposite();
        // pipes only take their own type, through a connected face which isn't blocked
        if (level.getBlockEntity(pos) instanceof PipeBlockEntity<?, ?> pipe) {
            return isPipe(level, pos, fluid) && pipe.isConnected(side) && !pipe.isBlocked(side);
        }

        MetaMachine machine = MetaMachine.getMachine(level, pos);
        if (machine == null) return true;
        AutoOutputTrait trait = machine.getTrait(AutoOutputTrait.class);
        if (trait == null) return true;
        // a machine's output side only takes input if it is allowed to
        if (fluid) {
            return trait.getFluidOutputDirection() != side || trait.allowsFluidInputFromOutputSide();
        }
        return trait.getItemOutputDirection() != side || trait.allowsItemInputFromOutputSide();
    }

    private static @Nullable Direction outputOf(Level level, BlockPos pos, boolean fluid) {
        Outputs outputs = outputsOf(level, pos);
        return fluid ? outputs.fluid() : outputs.item();
    }

    /** The directions this machine is actively auto-outputting to. */
    private static Outputs outputsOf(Level level, BlockPos pos) {
        MetaMachine machine = MetaMachine.getMachine(level, pos);
        if (machine == null) return Outputs.NONE;
        AutoOutputTrait trait = machine.getTrait(AutoOutputTrait.class);
        if (trait == null) return Outputs.NONE;

        Direction item = trait.supportsAutoOutputItems() && trait.isAutoOutputItems() ?
                trait.getItemOutputDirection() : null;
        Direction fluid = trait.supportsAutoOutputFluids() && trait.isAutoOutputFluids() ?
                trait.getFluidOutputDirection() : null;
        return new Outputs(item, fluid);
    }

    private static boolean isHoldingScanner(Player player) {
        return isScanner(player.getMainHandItem()) || isScanner(player.getOffhandItem());
    }

    private static boolean isScanner(ItemStack stack) {
        return stack.is(GTItems.PORTABLE_SCANNER.get()) || stack.is(GTItems.PORTABLE_DEBUG_SCANNER.get());
    }

    // Drawing
    private static void drawArrow(VertexConsumer buffer, Matrix4f pose, Arrow arrow) {
        Direction dir = arrow.dir();
        Vector3f d = dir.step();
        // p and q are the two axes perpendicular to the arrow. The arrow is drawn as two crossed flat shapes
        // so it can be seen from any angle.
        Vector3f p = dir.getAxis() == Direction.Axis.Y ? new Vector3f(1, 0, 0) : new Vector3f(0, 1, 0);
        Vector3f q = d.cross(p, new Vector3f());

        // centre of the face shared with the target block, nudged if both colors share a path
        Vec3 blockCenter = Vec3.atCenterOf(arrow.pos());
        Vector3f center = new Vector3f(
                (float) blockCenter.x + d.x * 0.5f + arrow.offset(),
                (float) blockCenter.y + d.y * 0.5f + arrow.offset(),
                (float) blockCenter.z + d.z * 0.5f + arrow.offset());

        drawFlatArrow(buffer, pose, center, d, p, arrow);
        drawFlatArrow(buffer, pose, center, d, q, arrow);
    }

    /** Draws a flat arrow plane, stretched by the arrow's length. A corner end has no head. */
    private static void drawFlatArrow(VertexConsumer buffer, Matrix4f pose, Vector3f c, Vector3f d, Vector3f s,
                                      Arrow arrow) {
        int color = arrow.fluid() ? FLUID_COLOR : ITEM_COLOR;
        float back = arrow.startCorner() ? -0.5f : -SHAFT_BACK;
        float end = arrow.length() + (arrow.endBend() ? 0.5f + SHAFT_HALF_WIDTH : HEAD_START);

        // shaft
        quad(buffer, pose, c, d, s, color,
                back, -SHAFT_HALF_WIDTH, end, -SHAFT_HALF_WIDTH,
                end, SHAFT_HALF_WIDTH, back, SHAFT_HALF_WIDTH);
        if (arrow.endBend()) return;
        // head
        quad(buffer, pose, c, d, s, color,
                end, -HEAD_HALF_WIDTH, end, HEAD_HALF_WIDTH,
                arrow.length() + TIP, 0, arrow.length() + TIP, 0);
    }

    /** @param ts four (along, sideways) pairs */
    private static void quad(VertexConsumer buffer, Matrix4f pose, Vector3f c, Vector3f d, Vector3f s, int color,
                             float... ts) {
        for (int i = 0; i < 8; i += 2) {
            float along = ts[i];
            float side = ts[i + 1];
            buffer.vertex(pose,
                    c.x + d.x * along + s.x * side,
                    c.y + d.y * along + s.y * side,
                    c.z + d.z * along + s.z * side)
                    .color(color)
                    .endVertex();
        }
    }
}
