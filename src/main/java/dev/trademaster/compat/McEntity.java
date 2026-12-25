package dev.trademaster.compat;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/** Version-gated entity accessors. {@code Entity.level()} replaced the {@code getLevel()}
 * accessor at 1.20. */
public final class McEntity {

	public static Level level(Entity entity) {
		//? if >=1.20 {
		return entity.level();
		//?} else {
		/*return entity.getLevel();*/
		//?}
	}

	/** Teleports an entity to {@code position} and clears any client-side interpolation
	 * state so it does not keep drifting toward an older server position. 1.21.5 added
	 * {@code snapTo}/{@code getInterpolation}; before that the lerp target fields had to be
	 * reset through {@code lerpTo(..., 0)} (which took an extra boolean before 1.21.1). */
	public static void snapPosition(Entity entity, Vec3 position) {
		//? if >=1.21.5 {
		/*entity.getInterpolation().cancel();
		entity.snapTo(position);*/
		//?} elif >=1.21.1 {
		entity.setPos(position);
		entity.setOldPosAndRot();
		entity.lerpTo(position.x, position.y, position.z, entity.getYRot(), entity.getXRot(), 0);
		//?} else {
		/*entity.setPos(position);
		entity.setOldPosAndRot();
		entity.lerpTo(position.x, position.y, position.z, entity.getYRot(), entity.getXRot(), 0, false);*/
		//?}
	}

	private McEntity() {}
}
