package com.markline;

import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** A running build. Moves and places like a normal player, so the server applies its usual rules. */
final class BuildJob {
	private static final double FLY_SPEED = 0.5;
	private static final double SEE_DISTANCE = 24;
	private static final int CONFIRM_TICKS = 30;
	private static final int STUCK_TICKS = 100;
	private static final int MAX_REJECTS = 5;
	private static final int MAX_WALK_REJECTS = 15;
	private static final int WALK_REACH = 6;
	private static final int WALK_SCAN = 24;

	private record Pending(long index, BlockPos pos, long tick) { }

	final ClientLevel level;
	private final MarkPlan plan;
	private final int y;
	private final BlockItem item;
	private final ArrayDeque<Pending> pending = new ArrayDeque<>();

	private long ticks;
	private long index;
	private long placed;
	private long skipped;
	private int rejects;
	private double budget;
	private boolean outOfItems;
	private boolean toldToWalk;
	private final BitSet done = new BitSet();
	private final Map<BlockPos, Long> tried = new HashMap<>();
	private double bestDistance = Double.MAX_VALUE;
	private int stuckTicks;

	BuildJob(ClientLevel level, MarkPlan plan, int y, BlockItem item) {
		this.level = level;
		this.plan = plan;
		this.y = y;
		this.item = item;
	}

	/** @return true when the job is over */
	boolean tick(Minecraft client, LocalPlayer player, int blocksPerSecond) {
		ticks++;
		budget = Math.min(budget + blocksPerSecond / 20.0, 1);

		if (!player.getAbilities().mayfly) {
			return walkTick(client, player);
		}

		if (!confirmPlaced(player)) {
			Chat.send("หยุดแล้ว: เซิร์ฟเวอร์ไม่ยอมให้วางตรงนี้ (อาจเป็นเขตที่ล็อกไว้ หรือวางกลางอากาศไม่ได้)", Chat.RED);
			return true;
		}

		skipFilled(player);

		if (index >= plan.blockCount()) {
			hover(player);

			if (!pending.isEmpty()) {
				return false;
			}

			finish();
			return true;
		}

		BlockPos pos = cell(index);

		if (!inReach(player, pos)) {
			moveTowards(player, pos);
			return false;
		}

		bestDistance = Double.MAX_VALUE;
		stuckTicks = 0;
		moveTowards(player, pos);

		if (budget < 1 || !selectItem(player)) {
			return false;
		}

		budget = 0;
		client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit(pos));

		// The client predicts the result; confirmPlaced checks later that the server agreed.
		pending.add(new Pending(index, pos, ticks));
		placed++;
		index++;
		return false;
	}

	private void finish() {
		if (placed == 0 && skipped == 0) {
			Chat.send("ไม่ได้วางเลย เพราะที่ y=" + y + " มีบล็อกอยู่แล้วทุกช่อง ลอง /mark y " + (y + 1), Chat.RED);
			return;
		}

		Chat.send("เสร็จแล้ว! วางบล็อก " + placed + " ก้อน"
				+ (skipped > 0 ? ", ข้ามเพราะเข้าไม่ถึง " + skipped + " ช่อง" : ""), Chat.GREEN);
	}

	/** Without flight the player walks, and any cell of any line that comes into reach is placed, nearest first. */
	private boolean walkTick(Minecraft client, LocalPlayer player) {
		if (!toldToWalk) {
			toldToWalk = true;
			Chat.send("โหมดนี้บินไม่ได้ เดินไปใกล้เส้นไหนก็ได้ ม็อดจะวางช่องที่เอื้อมถึงให้เอง", Chat.YELLOW);
		}

		for (Iterator<Map.Entry<BlockPos, Long>> it = tried.entrySet().iterator(); it.hasNext();) {
			Map.Entry<BlockPos, Long> entry = it.next();

			if (ticks - entry.getValue() < CONFIRM_TICKS) continue;

			it.remove();

			if (distance(player, entry.getKey()) > SEE_DISTANCE) continue;

			if (level.getBlockState(entry.getKey()).canBeReplaced()) {
				placed--;
				rejects++;
			} else {
				rejects = 0;
			}
		}

		if (rejects >= MAX_WALK_REJECTS) {
			Chat.send("หยุดแล้ว: เซิร์ฟเวอร์ไม่ยอมให้วางตรงนี้ (อาจเป็นเขตที่ล็อกไว้ หรือวางกลางอากาศไม่ได้)", Chat.RED);
			return true;
		}

		if (ticks % 10 == 1) {
			scan(player);

			if (done.cardinality() >= plan.blockCount()) {
				finish();
				return true;
			}

			BlockPos next = cell(done.nextClearBit(0));
			player.sendOverlayMessage(Chat.text("เหลือ " + (plan.blockCount() - done.cardinality()) + " ช่อง | ไปที่ "
					+ next.getX() + " " + next.getY() + " " + next.getZ(), Chat.YELLOW));
		}

		if (budget < 1 || player.isUsingItem()) {
			return false;
		}

		BlockPos target = nearestInReach(player);

		if (target == null || !selectItem(player)) {
			return false;
		}

		budget = 0;
		client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit(target));
		tried.put(target, ticks);
		placed++;
		return false;
	}

	/** Remembers which nearby cells hold a block; cells still waiting for the server do not count yet. */
	private void scan(LocalPlayer player) {
		BlockPos center = player.blockPosition();

		if (Math.abs(center.getY() - y) > WALK_SCAN) return;

		for (int x = center.getX() - WALK_SCAN; x <= center.getX() + WALK_SCAN; x++) {
			for (int z = center.getZ() - WALK_SCAN; z <= center.getZ() + WALK_SCAN; z++) {
				long cellIndex = plan.indexOf(x, z);

				if (cellIndex < 0) continue;

				BlockPos pos = new BlockPos(x, y, z);
				done.set((int) cellIndex, !level.getBlockState(pos).canBeReplaced() && !tried.containsKey(pos));
			}
		}
	}

	private BlockPos nearestInReach(LocalPlayer player) {
		BlockPos center = player.blockPosition();
		BlockPos best = null;
		double bestSoFar = Double.MAX_VALUE;

		for (int x = center.getX() - WALK_REACH; x <= center.getX() + WALK_REACH; x++) {
			for (int z = center.getZ() - WALK_REACH; z <= center.getZ() + WALK_REACH; z++) {
				if (plan.indexOf(x, z) < 0) continue;

				BlockPos pos = new BlockPos(x, y, z);
				double away = distance(player, pos);

				if (away < bestSoFar && inReach(player, pos) && !tried.containsKey(pos)
						&& !insidePlayer(player, pos) && level.getBlockState(pos).canBeReplaced()) {
					best = pos;
					bestSoFar = away;
				}
			}
		}

		return best;
	}

	/** The game refuses to place a block where the player is standing. */
	private static boolean insidePlayer(LocalPlayer player, BlockPos pos) {
		Vec3 feet = player.position();
		return Math.abs(feet.x - pos.getX() - 0.5) < 0.81 && Math.abs(feet.z - pos.getZ() - 0.5) < 0.81
				&& feet.y < pos.getY() + 1 && feet.y + 1.8 > pos.getY();
	}

	/** Goes back to the first block the server did not accept. Returns false after repeated refusals. */
	private boolean confirmPlaced(LocalPlayer player) {
		while (!pending.isEmpty() && ticks - pending.peek().tick() >= CONFIRM_TICKS) {
			Pending oldest = pending.poll();

			if (distance(player, oldest.pos()) > SEE_DISTANCE || !level.getBlockState(oldest.pos()).canBeReplaced()) {
				rejects = 0;
				continue;
			}

			placed -= pending.size() + 1;
			index = oldest.index();
			pending.clear();
			return ++rejects < MAX_REJECTS;
		}

		return true;
	}

	/** Never overwrites existing blocks. Only looks nearby, where chunks are certainly loaded. */
	private void skipFilled(LocalPlayer player) {
		while (index < plan.blockCount()) {
			BlockPos pos = cell(index);

			if (distance(player, pos) > SEE_DISTANCE || level.getBlockState(pos).canBeReplaced()) {
				return;
			}

			index++;
		}
	}

	private BlockPos cell(long i) {
		MarkPlan.Cell cell = plan.blockCell(i);
		return new BlockPos(cell.x(), y, cell.z());
	}

	private static double distance(LocalPlayer player, BlockPos pos) {
		return player.position().distanceTo(new Vec3(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5));
	}

	/** Clicks the top of the block below when there is one, otherwise the empty cell itself. */
	private BlockHitResult hit(BlockPos pos) {
		BlockPos below = new BlockPos(pos.getX(), pos.getY() - 1, pos.getZ());
		BlockState ground = level.getBlockState(below);
		boolean useGround = ground.isCollisionShapeFullBlock(level, below) && !ground.hasBlockEntity()
				&& level.getBlockState(pos).isAir();

		return new BlockHitResult(new Vec3(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5), Direction.UP, useGround ? below : pos, false);
	}

	private boolean inReach(LocalPlayer player, BlockPos pos) {
		Vec3 target = new Vec3(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
		return player.getEyePosition().distanceTo(target) <= player.blockInteractionRange() - 0.2;
	}

	private boolean selectItem(LocalPlayer player) {
		Inventory inventory = player.getInventory();

		if (matches(player.getMainHandItem())) {
			outOfItems = false;
			return true;
		}

		for (int slot = 0; slot < 9; slot++) {
			if (matches(inventory.getItem(slot))) {
				inventory.setSelectedSlot(slot);
				outOfItems = false;
				return true;
			}
		}

		if (!outOfItems) {
			outOfItems = true;
			Chat.send("ไม่มี " + Chat.nameOf(item) + " ในแถบ 1-9 ใส่เพิ่มแล้วจะทำต่อเอง หรือพิมพ์ /mark stop", Chat.RED);
		}

		return false;
	}

	private boolean matches(ItemStack stack) {
		return !stack.isEmpty() && stack.getItem() == item;
	}

	private void hover(LocalPlayer player) {
		if (player.getAbilities().flying) {
			player.setDeltaMovement(new Vec3(0, 0, 0));
		}
	}

	private void moveTowards(LocalPlayer player, BlockPos pos) {
		if (!player.getAbilities().mayfly) {
			return;
		}

		if (!player.getAbilities().flying) {
			player.getAbilities().flying = true;
			player.onUpdateAbilities();
		}

		Vec3 goal = new Vec3(pos.getX() + 0.5, pos.getY() + 2, pos.getZ() + 0.5);
		Vec3 delta = goal.subtract(player.position());
		double length = delta.length();
		Vec3 step = length > FLY_SPEED ? delta.scale(FLY_SPEED / length) : delta;

		// Rise over terrain that is in the way.
		if (player.horizontalCollision) {
			step = new Vec3(step.x, 0.4, step.z);
		}

		player.setDeltaMovement(step);

		if (inReach(player, pos)) {
			return;
		}

		if (length < bestDistance - 0.1) {
			bestDistance = length;
			stuckTicks = 0;
		} else if (++stuckTicks > STUCK_TICKS) {
			skipped++;
			index++;
			bestDistance = Double.MAX_VALUE;
			stuckTicks = 0;
		}
	}
}
