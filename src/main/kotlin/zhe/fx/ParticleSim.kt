package zhe.fx

import zhe.w3d.Vec3
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Slice 27 (Track A) — deterministic, fixed-step particle simulation
 * over [ParticleSystemTemplate]s, plus [FxWorld], the event-queue API
 * a game session fires presentation effects through.
 *
 * Time unit = one simulation FRAME (the INI corpus authors lifetimes,
 * burst delays and keyframe positions in frames; retail runs these at
 * its logic rate). The caller steps the world once per rendered frame
 * (or at its own fixed rate) — determinism only requires a fixed step
 * count per seed, which the tests prove.
 *
 * Presentation-only: the RNG is [FxRng] seeded per emitter from the
 * world seed + a spawn counter, so identical (seed, event sequence)
 * inputs reproduce identical particle states, and nothing here can
 * perturb the sim kernel's digests.
 */

/** One live particle. All motion values are per-frame. */
class Particle(
    val systemName: String,
    var x: Float, var y: Float, var z: Float,
    var vx: Float, var vy: Float, var vz: Float,
    /** Frames lived so far; the particle dies when age reaches [lifeFrames]. */
    var ageFrames: Int,
    val lifeFrames: Int,
    var size: Float,
    var sizeRate: Float,
    var angleZ: Float,
    var angularRateZ: Float,
    /** Per-particle sampled track values (sampled once at spawn from the template's key ranges). */
    val sampledAlpha: FloatArray,
    val sampledColorScale: Float,
    val velocityDamping: Float,
    val sizeRateDamping: Float,
    val angularDamping: Float
) {
    val alive: Boolean get() = ageFrames < lifeFrames

    /** Alpha at the particle's current age, lerped along the template's AlphaN keyframes. */
    fun alpha(template: ParticleSystemTemplate): Float {
        val keys = template.alphaKeys
        if (keys.isEmpty()) return 1f
        val sorted = keys.sortedBy { it.frame }
        val age = ageFrames.toFloat()
        if (age <= sorted.first().frame) return sampledAlpha[keyIndex(template, sorted.first())]
        if (age >= sorted.last().frame) return sampledAlpha[keyIndex(template, sorted.last())]
        for (i in 0 until sorted.size - 1) {
            val a = sorted[i]
            val b = sorted[i + 1]
            if (age >= a.frame && age <= b.frame) {
                val span = (b.frame - a.frame).toFloat()
                val t = if (span <= 0f) 0f else (age - a.frame) / span
                val va = sampledAlpha[keyIndex(template, a)]
                val vb = sampledAlpha[keyIndex(template, b)]
                return va + (vb - va) * t
            }
        }
        return sampledAlpha[keyIndex(template, sorted.last())]
    }

    /** RGB (0..255 floats, color-scale applied) at the current age, lerped along the ColorN keyframes. */
    fun color(template: ParticleSystemTemplate): Triple<Float, Float, Float> {
        val keys = template.colorKeys
        if (keys.isEmpty()) return Triple(255f, 255f, 255f)
        val sorted = keys.sortedBy { it.frame }
        val age = ageFrames.toFloat()
        fun at(k: FxColorKey) = Triple(k.r * sampledColorScale, k.g * sampledColorScale, k.b * sampledColorScale)
        if (age <= sorted.first().frame) return at(sorted.first())
        if (age >= sorted.last().frame) return at(sorted.last())
        for (i in 0 until sorted.size - 1) {
            val a = sorted[i]
            val b = sorted[i + 1]
            if (age >= a.frame && age <= b.frame) {
                val span = (b.frame - a.frame).toFloat()
                val t = if (span <= 0f) 0f else (age - a.frame) / span
                val (r1, g1, b1) = at(a)
                val (r2, g2, b2) = at(b)
                return Triple(r1 + (r2 - r1) * t, g1 + (g2 - g1) * t, b1 + (b2 - b1) * t)
            }
        }
        return at(sorted.last())
    }

    private fun keyIndex(template: ParticleSystemTemplate, key: FxAlphaKey): Int {
        val i = template.alphaKeys.indexOf(key)
        return if (i in sampledAlpha.indices) i else 0
    }
}

/**
 * One running instance of a [ParticleSystemTemplate] at a world
 * position. Emission model (retail fields): after InitialDelay, a
 * burst of BurstCount particles every BurstDelay frames, until
 * SystemLifetime frames have elapsed (0 = no limit; a one-shot system
 * emits exactly one burst cycle). Particles then live out their own
 * Lifetime under gravity, damping and drift.
 */
class ParticleEmitter(
    val template: ParticleSystemTemplate,
    val origin: Vec3,
    seed: Long
) {
    private val rng = FxRng(seed)
    val particles = ArrayList<Particle>()

    /** Frames this emitter has been stepped. */
    var ageFrames: Int = 0
        private set

    private var initialDelayLeft: Float = template.initialDelay.sample(rng)
    private var burstTimer: Float = 0f
    private var burstsFired: Int = 0

    /** True once the emitter will never spawn again AND every particle has died. */
    val finished: Boolean
        get() = !emitting && particles.isEmpty()

    var emitting: Boolean = true
        private set

    fun step() {
        ageFrames++
        // Age + integrate live particles.
        val it = particles.iterator()
        while (it.hasNext()) {
            val p = it.next()
            p.ageFrames++
            if (!p.alive) {
                it.remove()
                continue
            }
            p.vx = p.vx * p.velocityDamping + template.driftVelocity.x
            p.vy = p.vy * p.velocityDamping + template.driftVelocity.y
            p.vz = p.vz * p.velocityDamping + template.driftVelocity.z - template.gravity
            p.x += p.vx
            p.y += p.vy
            p.z += p.vz
            p.sizeRate *= p.sizeRateDamping
            p.size = maxOf(0f, p.size + p.sizeRate)
            p.angularRateZ *= p.angularDamping
            p.angleZ += p.angularRateZ
        }
        // Emission.
        if (!emitting) return
        if (template.systemLifetime > 0 && ageFrames > template.systemLifetime) {
            emitting = false
            return
        }
        if (initialDelayLeft > 0f) {
            initialDelayLeft -= 1f
            return
        }
        if (template.isOneShot && burstsFired >= 1) {
            emitting = false
            return
        }
        burstTimer -= 1f
        if (burstTimer <= 0f) {
            val count = template.burstCount.sample(rng)
            var n = count.toInt()
            if (count - n >= 0.5f) n++
            repeat(maxOf(0, n)) { spawnOne() }
            burstsFired++
            burstTimer = maxOf(1f, template.burstDelay.sample(rng))
        }
    }

    private fun spawnOne() {
        val t = template
        val pos = spawnPosition(t)
        val vel = spawnVelocity(t, pos)
        val life = maxOf(1, t.lifetime.sample(rng).toInt())
        val alpha = FloatArray(t.alphaKeys.size) { i -> t.alphaKeys[i].value.sample(rng) }
        particles += Particle(
            systemName = t.name,
            x = pos.x, y = pos.y, z = pos.z,
            vx = vel.x, vy = vel.y, vz = vel.z,
            ageFrames = 0,
            lifeFrames = life,
            size = t.size.sample(rng),
            sizeRate = t.sizeRate.sample(rng) + t.startSizeRate.sample(rng),
            angleZ = t.angleZ.sample(rng),
            angularRateZ = t.angularRateZ.sample(rng),
            sampledAlpha = alpha,
            sampledColorScale = t.colorScale.sample(rng).let { if (it == 0f) 1f else it },
            velocityDamping = t.velocityDamping.sample(rng).let { if (it == 0f) 1f else it },
            sizeRateDamping = t.sizeRateDamping.sample(rng).let { if (it == 0f) 1f else it },
            angularDamping = t.angularDamping.sample(rng).let { if (it == 0f) 1f else it }
        )
    }

    private fun spawnPosition(t: ParticleSystemTemplate): Vec3 {
        fun inside(scale: Float): Float = if (t.isHollow) scale else scale * sqrt(rng.nextFloat())
        return when (t.volumeType.uppercase()) {
            "SPHERE" -> {
                val d = rng.unitVector()
                val r = inside(t.volSphereRadius)
                Vec3(origin.x + d.x * r, origin.y + d.y * r, origin.z + d.z * r)
            }
            "CYLINDER" -> {
                val a = rng.nextFloat() * (2f * Math.PI.toFloat())
                val r = inside(t.volCylinderRadius)
                val along = (rng.nextFloat() - 0.5f) * t.volCylinderLength
                Vec3(origin.x + cos(a) * r, origin.y + sin(a) * r, origin.z + along)
            }
            "LINE" -> {
                val s = rng.nextFloat()
                Vec3(
                    origin.x + t.volLineStart.x + (t.volLineEnd.x - t.volLineStart.x) * s,
                    origin.y + t.volLineStart.y + (t.volLineEnd.y - t.volLineStart.y) * s,
                    origin.z + t.volLineStart.z + (t.volLineEnd.z - t.volLineStart.z) * s
                )
            }
            "BOX" -> Vec3(
                origin.x + (rng.nextFloat() * 2f - 1f) * t.volBoxHalfSize.x,
                origin.y + (rng.nextFloat() * 2f - 1f) * t.volBoxHalfSize.y,
                origin.z + (rng.nextFloat() * 2f - 1f) * t.volBoxHalfSize.z
            )
            else -> origin // POINT / NONE
        }
    }

    private fun spawnVelocity(t: ParticleSystemTemplate, pos: Vec3): Vec3 {
        return when (t.velocityType.uppercase()) {
            "ORTHO" -> Vec3(
                t.velOrtho.first.sample(rng),
                t.velOrtho.second.sample(rng),
                t.velOrtho.third.sample(rng)
            )
            "OUTWARD" -> {
                var dx = pos.x - origin.x
                var dy = pos.y - origin.y
                var dz = pos.z - origin.z
                val len = sqrt(dx * dx + dy * dy + dz * dz)
                if (len < 1e-6f) {
                    val d = rng.unitVector()
                    dx = d.x; dy = d.y; dz = d.z
                } else {
                    dx /= len; dy /= len; dz /= len
                }
                val speed = t.velOutward.sample(rng)
                val other = t.velOutwardOther.sample(rng)
                // VelOutwardOther: a second outward component in the
                // ground plane (retail uses it for flat blast rings).
                Vec3(dx * speed + dx * other, dy * speed + dy * other, dz * speed)
            }
            "SPHERICAL" -> {
                val d = rng.unitVector()
                val s = t.velSpherical.sample(rng)
                Vec3(d.x * s, d.y * s, d.z * s)
            }
            "HEMISPHERICAL" -> {
                var d = rng.unitVector()
                if (d.z < 0f) d = Vec3(d.x, d.y, -d.z)
                val s = t.velHemispherical.sample(rng)
                Vec3(d.x * s, d.y * s, d.z * s)
            }
            "CYLINDRICAL" -> {
                val a = rng.nextFloat() * (2f * Math.PI.toFloat())
                val radial = t.velCylindricalRadial.sample(rng)
                Vec3(cos(a) * radial, sin(a) * radial, t.velCylindricalNormal.sample(rng))
            }
            else -> Vec3(0f, 0f, 0f) // NONE
        }
    }
}

/**
 * Slice 28: STREAK ribbon geometry. A streak system's particles
 * form a chain IN SPAWN ORDER (the emitter's particle list is
 * append-ordered and removals preserve order): each consecutive
 * pair is one ribbon segment, tail at the older particle, head at
 * the younger. Widths are the particles' own current sizes (the
 * template's Size/SizeRate fields, already simulated); color and
 * alpha are the segment average of its two ends' tracks. The app
 * turns each segment into a camera-facing quad — no constants are
 * invented here: not the width, not the color, not the chain.
 */
class StreakSegment(
    val x0: Float, val y0: Float, val z0: Float,
    val x1: Float, val y1: Float, val z1: Float,
    /** Ribbon width at the tail (older) end. */
    val width0: Float,
    /** Ribbon width at the head (younger) end. */
    val width1: Float,
    val r: Float, val g: Float, val b: Float, val a: Float
)

object StreakGeometry {
    /** The ribbon segments of one live streak emitter (empty when fewer than two particles live). */
    fun segments(emitter: ParticleEmitter): List<StreakSegment> {
        val t = emitter.template
        if (t.renderKind != ParticleRenderKind.STREAK) return emptyList()
        val ps = emitter.particles
        if (ps.size < 2) return emptyList()
        val out = ArrayList<StreakSegment>(ps.size - 1)
        for (i in 0 until ps.size - 1) {
            val tail = ps[i]
            val head = ps[i + 1]
            val (r0, g0, b0) = tail.color(t)
            val (r1, g1, b1) = head.color(t)
            out += StreakSegment(
                tail.x, tail.y, tail.z, head.x, head.y, head.z,
                tail.size, head.size,
                (r0 + r1) / 2f, (g0 + g1) / 2f, (b0 + b1) / 2f,
                (tail.alpha(t) + head.alpha(t)) / 2f
            )
        }
        return out
    }
}

/**
 * Slice 28: one tumbling debris piece — the DRAWABLE render kind.
 * A DRAWABLE template's ParticleName is not a texture but a W3D
 * model name (the corpus's single DRAWABLE template,
 * CarCrushGlassDebris, names "GlassShard01"): firing the system
 * spawns the model as a physical shard that flies outward, tumbles
 * and falls, living exactly the template's Lifetime. Motion reuses
 * the template's own fields — OUTWARD velocity sampling, gravity,
 * velocity damping, AngularRateZ as the tumble rate — through the
 * same conventions [ParticleEmitter] integrates by. Presentation
 * state only, seeded like every other FX element.
 */
class DebrisPiece(
    /** The W3D model name to draw (the template's ParticleName). */
    val modelName: String,
    var x: Float, var y: Float, var z: Float,
    var vx: Float, var vy: Float, var vz: Float,
    var angleRad: Float,
    val angularRateRad: Float,
    var ageFrames: Int,
    val lifeFrames: Int,
    val velocityDamping: Float,
    /** The owning template's gravity (same sign convention as particles: positive pulls toward -Z). */
    val gravity: Float
) {
    val alive: Boolean get() = ageFrames < lifeFrames
}

/** The live debris field of an [FxWorld]: spawn on DRAWABLE fires, step with the world. */
class DebrisField(seed: Long) {
    private val rng = FxRng(seed)
    val pieces = ArrayList<DebrisPiece>()

    /** Spawn one burst of [template] (a DRAWABLE system) at [origin]: BurstCount shards. */
    fun spawn(template: ParticleSystemTemplate, origin: Vec3) {
        val count = template.burstCount.sample(rng)
        var n = count.toInt()
        if (count - n >= 0.5f) n++
        repeat(maxOf(1, n)) {
            val dir = rng.unitVector()
            val speed = template.velOutward.sample(rng)
            val life = maxOf(1, template.lifetime.sample(rng).toInt())
            pieces += DebrisPiece(
                modelName = template.particleTexture,
                x = origin.x, y = origin.y, z = origin.z,
                vx = dir.x * speed, vy = dir.y * speed, vz = dir.z * speed,
                angleRad = template.angleZ.sample(rng),
                angularRateRad = template.angularRateZ.sample(rng),
                ageFrames = 0,
                lifeFrames = life,
                velocityDamping = template.velocityDamping.sample(rng).let { if (it == 0f) 1f else it },
                gravity = template.gravity
            )
        }
    }

    /** Advance every piece one fixed step; dead pieces are dropped. */
    fun step() {
        val it = pieces.iterator()
        while (it.hasNext()) {
            val p = it.next()
            p.ageFrames++
            if (!p.alive) {
                it.remove()
                continue
            }
            p.vx *= p.velocityDamping
            p.vy *= p.velocityDamping
            p.vz = p.vz * p.velocityDamping - p.gravity
            p.x += p.vx
            p.y += p.vy
            p.z += p.vz
            p.angleRad += p.angularRateRad
        }
    }
}

/** A presentation effect event a game session can fire through [FxWorld]. */
sealed class FxEvent {
    abstract val fxListName: String
    abstract val position: Vec3

    /** A weapon fired: the caller passes the weapon's FireFX list name. */
    class Muzzle(override val fxListName: String, override val position: Vec3) : FxEvent()

    /** A projectile detonated / an explosion went off (ProjectileDetonationFX name). */
    class Explosion(override val fxListName: String, override val position: Vec3) : FxEvent()

    /** A unit took a visible hit (DamageFX major/minor list name). */
    class Damage(override val fxListName: String, override val position: Vec3) : FxEvent()

    /** A unit or building died (DeathFX list name). */
    class Death(override val fxListName: String, override val position: Vec3) : FxEvent()
}

/** A non-particle hook an FXList fired (the render/audio layers consume these). */
class FxHook(val kind: String, val detail: String, val position: Vec3)

/**
 * The FX world: live emitters + the event queue. A session enqueues
 * [FxEvent]s during its step; [drainEvents] (called once per frame by
 * the presentation layer) resolves them through the FXList db into
 * emitters and hooks. Deterministic: emitter seeds derive from the
 * world seed and a monotonically increasing spawn counter ONLY, never
 * from wall time.
 */
class FxWorld(
    val particleDb: ParticleSystemDb,
    val fxListDb: FxListDb,
    seed: Long
) {
    private val worldSeed = seed
    private var spawnCounter: Long = 0
    val emitters = ArrayList<ParticleEmitter>()

    /** Slice 28: live DRAWABLE debris pieces, stepped with the world. */
    val debris = DebrisField(seed * 31L + 7L)
    private val queue = ArrayDeque<FxEvent>()

    /** Hooks fired by drained events, in order (sounds, light pulses, shakes, scorches, tracers). */
    val hooks = ArrayList<FxHook>()

    val liveParticleCount: Int get() = emitters.sumOf { it.particles.size }

    fun enqueue(event: FxEvent) {
        queue.addLast(event)
    }

    /** Fire an FXList immediately at [position] (also the drain path for queued events). */
    fun fire(fxListName: String, position: Vec3) {
        val list = fxListDb.get(fxListName) ?: return
        for (entry in list.particles) {
            val template = particleDb.get(entry.systemName) ?: continue
            val origin = Vec3(
                position.x + entry.offset.x,
                position.y + entry.offset.y,
                position.z + entry.offset.z
            )
            if (template.renderKind == ParticleRenderKind.DRAWABLE) {
                // Slice 28: a DRAWABLE system spawns its named W3D
                // model as debris, never a point-particle emitter.
                debris.spawn(template, origin)
                hooks += FxHook("drawable", "${template.name}:${template.particleTexture}", position)
                continue
            }
            spawnCounter++
            emitters += ParticleEmitter(template, origin, worldSeed * 1_000_003L + spawnCounter)
        }
        for (s in list.sounds) hooks += FxHook("sound", s, position)
        for (p in list.lightPulses) hooks += FxHook("lightPulse", "${p.colorR},${p.colorG},${p.colorB} r=${p.radius}", position)
        for (s in list.shakes) hooks += FxHook("viewShake", s.type ?: "", position)
        for (s in list.scorches) hooks += FxHook("terrainScorch", "r=${s.radius} ${s.type ?: ""}", position)
        for (t in list.tracerNames) hooks += FxHook("tracer", t, position)
        for (n in list.atBoneLists) fire(n, position)
    }

    /** Resolve every queued event, in enqueue order. Returns how many events were drained. */
    fun drainEvents(): Int {
        var n = 0
        while (queue.isNotEmpty()) {
            val e = queue.removeFirst()
            fire(e.fxListName, e.position)
            n++
        }
        return n
    }

    /** Advance every live emitter one fixed step; finished emitters are dropped. */
    fun step() {
        val it = emitters.iterator()
        while (it.hasNext()) {
            val e = it.next()
            e.step()
            if (e.finished) it.remove()
        }
        debris.step()
    }
}
