package nan;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.state.BlockState;

import java.util.*;

/** Small grid A* for fake players: walk, step up 1, drop up to 3. */
public final class NanPathing {
    /** How many path searches may run per server tick (shared by all Nan). */
    public static int budget = 4;
    private static final int MAX_NODES = 450;
    private static final int[][] DIRS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    public record Result(List<BlockPos> nodes, boolean complete) {}

    private static final class Node {
        final BlockPos pos;
        final Node parent;
        final double g;
        final double h;
        boolean closed;

        Node(BlockPos pos, Node parent, double g, double h) {
            this.pos = pos;
            this.parent = parent;
            this.g = g;
            this.h = h;
        }
    }

    public static boolean passable(ServerLevel level, BlockPos pos) {
        if (!level.hasChunkAt(pos)) return false;
        BlockState s = level.getBlockState(pos);
        if (!s.getCollisionShape(level, pos).isEmpty()) return false;
        if (s.getFluidState().is(FluidTags.LAVA)) return false;
        return !s.is(BlockTags.FIRE);
    }

    private static boolean solidBelow(ServerLevel level, BlockPos pos) {
        BlockPos b = pos.below();
        return !level.getBlockState(b).getCollisionShape(level, b).isEmpty();
    }

    private static boolean canStand(ServerLevel level, BlockPos pos) {
        return passable(level, pos) && passable(level, pos.above()) && solidBelow(level, pos);
    }

    private static double heuristic(BlockPos a, BlockPos b) {
        return Math.abs(a.getX() - b.getX()) + Math.abs(a.getZ() - b.getZ()) + Math.abs(a.getY() - b.getY()) * 0.5;
    }

    private static boolean isGoal(BlockPos p, BlockPos goal) {
        return Math.abs(p.getX() - goal.getX()) <= 1
                && Math.abs(p.getZ() - goal.getZ()) <= 1
                && Math.abs(p.getY() - goal.getY()) <= 2;
    }

    private static void push(PriorityQueue<Node> open, Map<Long, Node> all, Node cur, BlockPos pos, double cost, BlockPos goal) {
        long key = pos.asLong();
        double ng = cur.g + cost;
        Node ex = all.get(key);
        if (ex != null && ex.g <= ng) return;
        if (ex != null) ex.closed = true;
        Node nn = new Node(pos, cur, ng, heuristic(pos, goal));
        all.put(key, nn);
        open.add(nn);
    }

    public static Result find(ServerLevel level, BlockPos start, BlockPos goal) {
        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(n -> n.g + n.h));
        Map<Long, Node> all = new HashMap<>();
        Node s = new Node(start, null, 0, heuristic(start, goal));
        open.add(s);
        all.put(start.asLong(), s);
        Node best = s;
        int expanded = 0;

        while (!open.isEmpty() && expanded < MAX_NODES) {
            Node cur = open.poll();
            if (cur.closed) continue;
            cur.closed = true;
            expanded++;
            if (isGoal(cur.pos, goal)) return build(cur, true);
            if (cur.h < best.h) best = cur;

            BlockPos here = cur.pos;
            for (int[] d : DIRS) {
                BlockPos same = new BlockPos(here.getX() + d[0], here.getY(), here.getZ() + d[1]);

                if (canStand(level, same)) {
                    push(open, all, cur, same, 1.0, goal);
                } else if (passable(level, same) && passable(level, same.above())) {
                    // no floor: drop down up to 3 blocks
                    for (int k = 1; k <= 3; k++) {
                        BlockPos dn = same.below(k);
                        if (!passable(level, dn)) break;
                        if (canStand(level, dn)) {
                            push(open, all, cur, dn, 1.0 + 0.5 * k, goal);
                            break;
                        }
                    }
                }

                // step up one block
                BlockPos up = same.above();
                if (passable(level, here.above(2)) && canStand(level, up)) {
                    push(open, all, cur, up, 1.6, goal);
                }
            }
        }
        return build(best, false);
    }

    private static Result build(Node end, boolean complete) {
        List<BlockPos> out = new ArrayList<>();
        for (Node n = end; n.parent != null; n = n.parent) out.add(n.pos);
        Collections.reverse(out);
        return new Result(out, complete);
    }
}
