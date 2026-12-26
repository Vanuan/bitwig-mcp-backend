package dev.bitwigmcp;

import dev.bitwigmcp.reflect.ReflectionRuntime;
import dev.bitwigmcp.reflect.ReflectionUnavailable;

import java.lang.reflect.Method;
import java.util.List;

/**
 * Bitwig 5.2/6.1 group operations that the public Controller API does not expose.
 *
 * The UI's own track-selection operations are used:
 *   5.2:   BKs.caD() singleton -> c_(List) group, iah(List) ungroup, parent TWQ()
 *   6.1.10: qxd.OsS() singleton -> hHo(List, null) group, pHP(List, null) ungroup,
 *          parent gCR()
 *
 * Group operations run asynchronously in Bitwig's document model; callers poll
 * the public TrackBank until the group parent changes and the new group settles.
 */
final class TrackGroupReflection {
    private TrackGroupReflection() {}

    static boolean isAvailable(ClassLoader loader) {
        try {
            return ReflectionRuntime.hasOp("track.groupOps.instance")
                    && ReflectionRuntime.hasOp("track.groupOps.group")
                    && ReflectionRuntime.hasOp("track.groupOps.ungroup")
                    && ReflectionRuntime.hasOp("track.parent");
        } catch (Throwable ignored) {
            return false;
        }
    }

    static Object parentOf(Object trackTarget, ClassLoader loader) throws Exception {
        Method parent = ReflectionRuntime.resolveOp("track.parent", loader);
        parent.setAccessible(true);
        return parent.invoke(trackTarget);
    }

    static void group(List<Object> trackTargets, ClassLoader loader) throws Exception {
        if (trackTargets == null || trackTargets.isEmpty()) {
            throw new IllegalArgumentException("at least one track is required");
        }
        Object ops = ReflectionRuntime.resolveOp("track.groupOps.instance", loader).invoke(null);
        Method group = ReflectionRuntime.resolveOp("track.groupOps.group", loader);
        group.setAccessible(true);
        if (group.getParameterCount() == 1) {
            group.invoke(ops, trackTargets);
        } else {
            group.invoke(ops, trackTargets, null);
        }
    }

    static void ungroup(List<Object> groupTargets, ClassLoader loader) throws Exception {
        if (groupTargets == null || groupTargets.isEmpty()) {
            throw new IllegalArgumentException("at least one group track is required");
        }
        Object ops = ReflectionRuntime.resolveOp("track.groupOps.instance", loader).invoke(null);
        Method ungroup = ReflectionRuntime.resolveOp("track.groupOps.ungroup", loader);
        ungroup.setAccessible(true);
        if (ungroup.getParameterCount() == 1) {
            ungroup.invoke(ops, groupTargets);
        } else {
            ungroup.invoke(ops, groupTargets, null);
        }
    }

    static void move(List<Object> trackTargets, Object sourceParent, Object targetGroup,
                     int mainIndex, int effectIndex, ClassLoader loader) throws Exception {
        if (trackTargets == null || trackTargets.isEmpty()) {
            throw new IllegalArgumentException("at least one track is required");
        }
        if (targetGroup == null) {
            throw new IllegalArgumentException("target group is required");
        }
        if (!ReflectionRuntime.hasOp("track.group.moveTracks")) {
            throw new ReflectionUnavailable("group move is not mapped for this host profile");
        }
        Method move = ReflectionRuntime.resolveOp("track.group.moveTracks", loader);
        move.setAccessible(true);
        move.invoke(targetGroup, sourceParent, trackTargets, mainIndex, effectIndex);
    }
}
