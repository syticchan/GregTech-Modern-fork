package com.gregtechceu.gtceu.client.renderer;

import com.gregtechceu.gtceu.api.blockentity.PipeBlockEntity;
import com.gregtechceu.gtceu.api.capability.recipe.IO;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import com.gregtechceu.gtceu.api.machine.multiblock.MultiblockControllerMachine;
import com.gregtechceu.gtceu.api.machine.multiblock.part.MultiblockPartMachine;
import com.gregtechceu.gtceu.api.machine.multiblock.part.TieredIOPartMachine;
import com.gregtechceu.gtceu.common.blockentity.FluidPipeBlockEntity;
import com.gregtechceu.gtceu.common.blockentity.ItemPipeBlockEntity;
import com.gregtechceu.gtceu.common.data.GTItems;
import com.gregtechceu.gtceu.common.machine.multiblock.part.CokeOvenHatch;
import com.gregtechceu.gtceu.common.machine.multiblock.part.DualHatchPartMachine;
import com.gregtechceu.gtceu.common.machine.multiblock.part.FluidHatchPartMachine;
import com.gregtechceu.gtceu.common.machine.multiblock.part.ItemBusPartMachine;
import com.gregtechceu.gtceu.common.machine.trait.AutoOutputTrait;
import com.gregtechceu.gtceu.utils.GTTransferUtils;
import com.gregtechceu.gtceu.utils.GTUtil;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.FastColor;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import org.apache.commons.lang3.mutable.MutableBoolean;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.*;

/**
 * Draws translucent arrows along an item/fluid auto-output chain.
 * Orange arrows are item outputs, blue arrows are fluid outputs, blended with the paint color of multiblock parts.
 * Shared multiblock parts are outlined in yellow. The overlay only exists while the player holds the portable scanner.
 */
@OnlyIn(Dist.CLIENT)
public class OutputChainRenderer {

    public static final OutputChainRenderer INSTANCE = new OutputChainRenderer();

    private static final int MAX_BLOCKS = 256;
    private static final int NO_PAINT = -1;

    private static final int ITEM_COLOR = FastColor.ARGB32.color(150, 255, 140, 0);
    private static final int FLUID_COLOR = FastColor.ARGB32.color(150, 64, 128, 255);
    private static final int SHARED_COLOR = FastColor.ARGB32.color(200, 255, 230, 0);
    private static final float OUTLINE_HALF_WIDTH = 0.02f;

    // arrow dimensions in blocks, measured from the centre of the shared face along the arrow direction
    private static final float SHAFT_BACK = 0.28f;
    private static final float SHAFT_HALF_WIDTH = 0.05f;
    private static final float HEAD_START = 0.02f;
    private static final float HEAD_HALF_WIDTH = 0.15f;
    private static final float TIP = 0.32f;
    // item and fluid arrows offset, applied on every axis so corners stay connected
    private static final float SHARED_OFFSET = 0.09f;

    private @Nullable ResourceKey<Level> dimension;
    private Chain chain = Chain.EMPTY;

    // length is the number of extra blocks a straight run covers past its first block
    private record Arrow(BlockPos pos, Direction dir, int color, float offset, int length, boolean startBend,
                         boolean endBend) {}

    // shared parts belong to more than one multiblock, incomplete means part of the chain wasn't traced
    private record Chain(List<Arrow> arrows, List<BlockPos> sharedParts, boolean incomplete) {

        static final Chain EMPTY = new Chain(List.of(), List.of(), false);
    }

    private record Outputs(@Nullable Direction item, @Nullable Direction fluid) {

        static final Outputs NONE = new Outputs(null, null);
    }

    /** Takes a snapshot of the chain, which stays as it is until the next scan. */
    public void setStart(@Nullable BlockPos pos) {
        Minecraft mc = Minecraft.getInstance();
        Level level = mc.level;
        if (pos == null || level == null) {
            clear();
            return;
        }
        this.dimension = level.dimension();
        this.chain = trace(level, pos);
        if (chain.incomplete() && mc.player != null) {
            mc.player.sendSystemMessage(
                    Component.translatable("item.gtceu.behavior.portable_scanner.output_chain_incomplete")
                            .withStyle(ChatFormatting.YELLOW));
        }
    }

    public void clear() {
        this.dimension = null;
        this.chain = Chain.EMPTY;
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
        if (chain.arrows().isEmpty() && chain.sharedParts().isEmpty() || !camera.isInitialized()) return;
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
        chain.sharedParts().forEach(pos -> drawOutline(buffer, pose, pos));
        chain.arrows().forEach(arrow -> drawArrow(buffer, pose, arrow));
        poseStack.popPose();
        bufferSource.endBatch();

        RenderSystem.enableCull();
        RenderSystem.enableDepthTest();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
    }

    private static boolean isHoldingScanner(Player player) {
        return isScanner(player.getMainHandItem()) || isScanner(player.getOffhandItem());
    }

    private static boolean isScanner(ItemStack stack) {
        return stack.is(GTItems.PORTABLE_SCANNER.get()) || stack.is(GTItems.PORTABLE_DEBUG_SCANNER.get());
    }

    // Tracing
    private static Chain trace(Level level, BlockPos start) {
        Map<BlockPos, Integer> paints = new HashMap<>();
        MutableBoolean incomplete = new MutableBoolean();
        Set<BlockPos> blocks = findChain(level, start, paints, incomplete);

        Map<BlockPos, Map<Direction, Integer>> items = edgesOf(level, blocks, paints, false);
        Map<BlockPos, Map<Direction, Integer>> fluids = edgesOf(level, blocks, paints, true);

        // separate the two colors if they use the same path anywhere
        boolean shared = items.entrySet().stream().anyMatch(entry -> entry.getValue().keySet().stream()
                .anyMatch(dir -> fluids.getOrDefault(entry.getKey(), Map.of()).containsKey(dir)));
        float offset = shared ? SHARED_OFFSET : 0;

        List<Arrow> arrows = new ArrayList<>();
        addRuns(level, arrows, items, false, -offset);
        addRuns(level, arrows, fluids, true, offset);

        List<BlockPos> sharedParts = blocks.stream()
                .filter(pos -> MetaMachine.getMachine(level, pos) instanceof MultiblockPartMachine part &&
                        part.getControllers().size() > 1)
                .toList();
        return new Chain(arrows, sharedParts, incomplete.booleanValue());
    }

    /** Every machine and pipe of the chain, in both directions. Also collects the paint of multiblock parts. */
    private static Set<BlockPos> findChain(Level level, BlockPos start, Map<BlockPos, Integer> paints,
                                           MutableBoolean incomplete) {
        Set<BlockPos> blocks = new LinkedHashSet<>();
        Deque<BlockPos> queue = new ArrayDeque<>();
        // parts reached through a multiblock don't jump again, so colors don't leak into each other
        Set<BlockPos> jumped = new HashSet<>();

        MetaMachine startMachine = MetaMachine.getMachine(level, start);
        if (startMachine == null) return blocks;
        blocks.add(start);
        queue.add(start);

        // the controller and every part show the whole multiblock
        for (MultiblockControllerMachine controller : controllersOf(startMachine)) {
            for (MultiblockPartMachine part : controller.getParts()) {
                if (!isInputPart(part) && !isOutputPart(part)) continue;
                BlockPos pos = part.getBlockPos();
                jumped.add(pos);
                if (part.getPaintingColor() != NO_PAINT) paints.put(pos, part.getPaintingColor());
                if (blocks.add(pos)) queue.add(pos);
            }
        }

        while (!queue.isEmpty() && blocks.size() < MAX_BLOCKS) {
            BlockPos pos = queue.remove();
            for (Direction dir : GTUtil.DIRECTIONS) {
                BlockPos next = pos.relative(dir);
                if (!level.isLoaded(next)) {
                    incomplete.setTrue();
                    continue;
                }
                if (!blocks.contains(next) && (feeds(level, pos, next) || feeds(level, next, pos))) {
                    blocks.add(next);
                    queue.add(next);
                }
            }

            if (!(MetaMachine.getMachine(level, pos) instanceof MultiblockPartMachine part)) continue;
            if (part.getPaintingColor() != NO_PAINT) paints.put(pos, part.getPaintingColor());
            if (jumped.contains(pos)) continue;

            for (MultiblockControllerMachine controller : part.getControllers()) {
                List<MultiblockPartMachine> parts = controller.getParts();
                for (MultiblockPartMachine other : parts) {
                    boolean linked = isInputPart(part) && isOutputPart(other) && isLinked(part, other, parts) ||
                            isOutputPart(part) && isInputPart(other) && isLinked(other, part, parts);
                    BlockPos otherPos = other.getBlockPos();
                    if (!linked || !blocks.add(otherPos)) continue;

                    jumped.add(otherPos);
                    queue.add(otherPos);
                    // an unpainted part takes over the paint of the path leading to it
                    int paint = other.getPaintingColor() != NO_PAINT ? other.getPaintingColor() :
                            part.getPaintingColor();
                    if (paint != NO_PAINT) paints.put(otherPos, paint);
                }
            }
        }
        if (!queue.isEmpty()) incomplete.setTrue();
        return blocks;
    }

    private static Collection<MultiblockControllerMachine> controllersOf(MetaMachine machine) {
        if (machine instanceof MultiblockControllerMachine controller) return List.of(controller);
        if (machine instanceof MultiblockPartMachine part) return part.getControllers();
        return List.of();
    }

    /** Painted inputs go to outputs of the same paint, or to unpainted ones if there are none. */
    private static boolean isLinked(MultiblockPartMachine input, MultiblockPartMachine output,
                                    List<MultiblockPartMachine> parts) {
        int paint = input.getPaintingColor();
        if (paint == NO_PAINT || output.getPaintingColor() == paint) return true;
        return output.getPaintingColor() == NO_PAINT &&
                parts.stream().noneMatch(part -> isOutputPart(part) && part.getPaintingColor() == paint);
    }

    private static boolean isInputPart(MultiblockPartMachine part) {
        if (part instanceof CokeOvenHatch) return true;
        return (part instanceof ItemBusPartMachine || part instanceof FluidHatchPartMachine) &&
                ((TieredIOPartMachine) part).getIo() != IO.OUT;
    }

    private static boolean isOutputPart(MultiblockPartMachine part) {
        if (part instanceof CokeOvenHatch) return true;
        return (part instanceof ItemBusPartMachine || part instanceof FluidHatchPartMachine) &&
                ((TieredIOPartMachine) part).getIo() != IO.IN;
    }

    /** Whether this part is a bus or hatch which actively draws this type from its front. */
    private static boolean canPull(MultiblockPartMachine part, boolean fluid) {
        if (!(part instanceof TieredIOPartMachine io) || !io.isWorkingEnabled() || !isInputPart(part)) return false;
        if (part instanceof DualHatchPartMachine) return true;
        return fluid ? part instanceof FluidHatchPartMachine : part instanceof ItemBusPartMachine;
    }

    /** Every direction items or fluids move in, with the paint of that path, for each block of the chain. */
    private static Map<BlockPos, Map<Direction, Integer>> edgesOf(Level level, Set<BlockPos> blocks,
                                                                  Map<BlockPos, Integer> paints, boolean fluid) {
        Map<BlockPos, Map<Direction, Integer>> edges = new HashMap<>();
        for (BlockPos pos : blocks) {
            Direction dir = outputOf(level, pos, fluid);
            if (dir == null) continue;
            BlockPos next = pos.relative(dir);
            // parts show their arrow even with nothing in front of them
            boolean isPart = MetaMachine.getMachine(level, pos) instanceof MultiblockPartMachine;
            if (level.isEmptyBlock(next) ? !isPart : !acceptsInput(level, next, dir, fluid)) continue;

            int paint = paints.getOrDefault(pos, NO_PAINT);
            if (isPipe(level, next, fluid)) {
                tracePipes(level, blocks, edges, paints, pos, next, fluid);
                // still draw the output if the pipes lead nowhere
                edges.computeIfAbsent(pos, $ -> new EnumMap<>(Direction.class)).putIfAbsent(dir, paint);
            } else {
                addEdge(edges, pos, dir, paint != NO_PAINT ? paint : paints.getOrDefault(next, NO_PAINT));
            }
        }
        addInputArrows(level, blocks, edges, paints, fluid);
        return edges;
    }

    /** Input buses and hatches pull from their front, so they get an arrow pointing into them. */
    private static void addInputArrows(Level level, Set<BlockPos> blocks,
                                       Map<BlockPos, Map<Direction, Integer>> edges,
                                       Map<BlockPos, Integer> paints, boolean fluid) {
        for (BlockPos pos : blocks) {
            if (!(MetaMachine.getMachine(level, pos) instanceof MultiblockPartMachine part)) continue;
            if (!canPull(part, fluid)) continue;

            Direction front = part.getFrontFacing();
            BlockPos source = pos.relative(front);
            // same pipe rule as outputs: it has to be the right type and connected
            if (level.getBlockEntity(source) instanceof PipeBlockEntity<?, ?> pipe &&
                    (!isPipe(level, source, fluid) || !pipe.isConnected(front.getOpposite()))) {
                continue;
            }
            edges.computeIfAbsent(source, $ -> new EnumMap<>(Direction.class))
                    .putIfAbsent(front.getOpposite(), paints.getOrDefault(pos, NO_PAINT));
        }
    }

    /** Adds the paths leading from a source machine, through pipes, to every destination. */
    private static void tracePipes(Level level, Set<BlockPos> blocks, Map<BlockPos, Map<Direction, Integer>> edges,
                                   Map<BlockPos, Integer> paints, BlockPos source, BlockPos entry, boolean fluid) {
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

                int paint = paints.getOrDefault(source, paints.getOrDefault(next, NO_PAINT));
                addEdge(edges, pos, dir, paint);
                // walk back to the source
                for (BlockPos child = pos; !child.equals(source); child = parents.get(child)) {
                    BlockPos parent = parents.get(child);
                    addEdge(edges, parent, directionTo(parent, child), paint);
                }
            }
        }
    }

    /** Merges outputs which continue in a straight line into one long arrow. */
    private static void addRuns(Level level, List<Arrow> result, Map<BlockPos, Map<Direction, Integer>> edges,
                                boolean fluid, float offset) {
        edges.forEach((pos, dirs) -> dirs.forEach((dir, paint) -> {
            // only the first block of a run creates an arrow
            if (paint.equals(paintAt(edges, pos.relative(dir.getOpposite()), dir))) return;

            int length = 0;
            while (paint.equals(paintAt(edges, pos.relative(dir, length + 1), dir))) {
                length++;
            }

            // a run which turns inside a pipe is joined at the pipe's centre
            BlockPos end = pos.relative(dir, length + 1);
            boolean startBend = isPipe(level, pos, fluid);
            boolean endBend = isPipe(level, end, fluid) && edges.containsKey(end);
            int color = blend(fluid ? FLUID_COLOR : ITEM_COLOR, paint);
            result.add(new Arrow(pos, dir, color, offset, length, startBend, endBend));
        }));
    }

    /** Half the base color, half the paint color. */
    private static int blend(int color, int paint) {
        if (paint == NO_PAINT) return color;
        return FastColor.ARGB32.color(FastColor.ARGB32.alpha(color),
                (FastColor.ARGB32.red(color) + FastColor.ARGB32.red(paint)) / 2,
                (FastColor.ARGB32.green(color) + FastColor.ARGB32.green(paint)) / 2,
                (FastColor.ARGB32.blue(color) + FastColor.ARGB32.blue(paint)) / 2);
    }

    // paths with different paints sharing a segment fall back to the normal color
    private static void addEdge(Map<BlockPos, Map<Direction, Integer>> edges, BlockPos pos, Direction dir,
                                int paint) {
        edges.computeIfAbsent(pos, $ -> new EnumMap<>(Direction.class))
                .merge(dir, paint, (a, b) -> a.equals(b) ? a : NO_PAINT);
    }

    private static @Nullable Integer paintAt(Map<BlockPos, Map<Direction, Integer>> edges, BlockPos pos,
                                             Direction dir) {
        return edges.getOrDefault(pos, Map.of()).get(dir);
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
            if (pulls(level, from, to, fluid)) return true;
        }
        return false;
    }

    /** Whether the part at to draws from the machine at from. */
    private static boolean pulls(Level level, BlockPos from, BlockPos to, boolean fluid) {
        if (MetaMachine.getMachine(level, from) == null ||
                !(MetaMachine.getMachine(level, to) instanceof MultiblockPartMachine part)) {
            return false;
        }
        Direction front = part.getFrontFacing();
        if (!canPull(part, fluid) || !to.relative(front).equals(from)) return false;
        return fluid ? GTTransferUtils.hasAdjacentFluidHandler(level, to, front) :
                GTTransferUtils.hasAdjacentItemHandler(level, to, front);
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
        // multiblock parts only take input through buses and hatches of the right type
        if (machine instanceof MultiblockPartMachine part) {
            if (!isInputPart(part)) return false;
            if (part instanceof CokeOvenHatch || part instanceof DualHatchPartMachine) return true;
            return fluid ? part instanceof FluidHatchPartMachine : part instanceof ItemBusPartMachine;
        }
        // a machine's output side only takes input if it is allowed to
        AutoOutputTrait trait = machine == null ? null : machine.getTrait(AutoOutputTrait.class);
        if (trait != null) {
            boolean closed = fluid ?
                    trait.getFluidOutputDirection() == side && !trait.allowsFluidInputFromOutputSide() :
                    trait.getItemOutputDirection() == side && !trait.allowsItemInputFromOutputSide();
            if (closed) return false;
        }
        // anything else needs an inventory or tank on that side
        BlockPos from = pos.relative(side);
        return fluid ? GTTransferUtils.hasAdjacentFluidHandler(level, from, dir) :
                GTTransferUtils.hasAdjacentItemHandler(level, from, dir);
    }

    private static @Nullable Direction outputOf(Level level, BlockPos pos, boolean fluid) {
        Outputs outputs = outputsOf(level, pos);
        return fluid ? outputs.fluid() : outputs.item();
    }

    /** The directions this machine is actively auto-outputting to. */
    private static Outputs outputsOf(Level level, BlockPos pos) {
        MetaMachine machine = MetaMachine.getMachine(level, pos);
        if (machine == null) return Outputs.NONE;
        if (machine instanceof MultiblockPartMachine part) return partOutputsOf(part);
        AutoOutputTrait trait = machine.getTrait(AutoOutputTrait.class);
        if (trait == null) return Outputs.NONE;

        Direction item = trait.supportsAutoOutputItems() && trait.isAutoOutputItems() ?
                trait.getItemOutputDirection() : null;
        Direction fluid = trait.supportsAutoOutputFluids() && trait.isAutoOutputFluids() ?
                trait.getFluidOutputDirection() : null;
        return new Outputs(item, fluid);
    }

    private static Outputs partOutputsOf(MultiblockPartMachine part) {
        Direction front = part.getFrontFacing();
        if (part instanceof CokeOvenHatch) {
            return part.isFormed() ? new Outputs(front, front) : Outputs.NONE;
        }
        if (!isOutputPart(part) || !(part instanceof TieredIOPartMachine io) || !io.isWorkingEnabled()) {
            return Outputs.NONE;
        }

        // parts doing both push out of their back
        Direction dir = io.getIo() == IO.BOTH ? front.getOpposite() : front;
        if (part instanceof DualHatchPartMachine) return new Outputs(dir, dir);
        return part instanceof FluidHatchPartMachine ? new Outputs(null, dir) : new Outputs(dir, null);
    }

    // Drawing
    private static void drawOutline(VertexConsumer buffer, Matrix4f pose, BlockPos pos) {
        Vector3f[] axes = { new Vector3f(1, 0, 0), new Vector3f(0, 1, 0), new Vector3f(0, 0, 1) };
        float w = OUTLINE_HALF_WIDTH;
        for (int a = 0; a < 3; a++) {
            Vector3f d = axes[a], s = axes[(a + 1) % 3], t = axes[(a + 2) % 3];
            // the four edges running along this axis
            for (int i = 0; i < 4; i++) {
                Vector3f corner = new Vector3f(pos.getX(), pos.getY(), pos.getZ());
                if ((i & 1) != 0) corner.add(s);
                if ((i & 2) != 0) corner.add(t);
                quad(buffer, pose, corner, d, s, SHARED_COLOR, 0, -w, 1, -w, 1, w, 0, w);
                quad(buffer, pose, corner, d, t, SHARED_COLOR, 0, -w, 1, -w, 1, w, 0, w);
            }
        }
    }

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

    /** Draws a flat arrow plane, stretched by the arrow's length. A bending end has no head. */
    private static void drawFlatArrow(VertexConsumer buffer, Matrix4f pose, Vector3f c, Vector3f d, Vector3f s,
                                      Arrow arrow) {
        // the offset also moves the arrow along its direction, undo that on ends which don't bend
        float shift = arrow.offset() * (d.x + d.y + d.z);
        float back = arrow.startBend() ? -0.5f : -SHAFT_BACK - shift;
        float end = arrow.length() + (arrow.endBend() ? 0.5f + SHAFT_HALF_WIDTH : HEAD_START - shift);
        float tip = arrow.length() + TIP - shift;

        // shaft
        quad(buffer, pose, c, d, s, arrow.color(),
                back, -SHAFT_HALF_WIDTH, end, -SHAFT_HALF_WIDTH,
                end, SHAFT_HALF_WIDTH, back, SHAFT_HALF_WIDTH);
        if (arrow.endBend()) return;
        // head
        quad(buffer, pose, c, d, s, arrow.color(),
                end, -HEAD_HALF_WIDTH, end, HEAD_HALF_WIDTH,
                tip, 0, tip, 0);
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
