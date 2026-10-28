package zhe.fx

import zhe.ini.IniBlock
import zhe.ini.IniDocument
import zhe.ini.IniParser
import zhe.w3d.Vec3
import java.io.File
import kotlin.math.sqrt

/**
 * Stage 4 slice 27 (Track A) — the ParticleSystem / FXList layer the
 * engine never had. Everything in this package is PRESENTATION state:
 * it reads the game's own INI data and simulates deterministically
 * from its own seeded RNG ([FxRng]), completely separate from the sim
 * kernel — no sim digest can move because of anything here.
 *
 * Census grounding (measured 2026-10-27 over the extracted retail
 * corpus; full notes in out/fx-census-slice27.md): ParticleSystem.ini
 * carries 1,087 templates and EVERY one declares the same 48 base
 * fields, so the template below is a full-fidelity model of the
 * retail schema, not a sampled approximation.
 */

/** A retail `min max` pair; most particle parameters are authored as ranges sampled per particle/burst. */
class FxRange(val min: Float, val max: Float) {
    fun sample(rng: FxRng): Float = if (min == max) min else min + rng.nextFloat() * (max - min)
    override fun toString(): String = "$min..$max"

    companion object {
        val ZERO = FxRange(0f, 0f)

        /** Parse the first two whitespace-separated floats of [text]; a lone value is a point range. */
        fun parse(text: String?): FxRange {
            if (text == null) return ZERO
            val parts = text.trim().split(WHITESPACE).filter { it.isNotEmpty() }
            val a = parts.getOrNull(0)?.toFloatOrNull() ?: return ZERO
            val b = parts.getOrNull(1)?.toFloatOrNull() ?: return FxRange(a, a)
            return FxRange(a, b)
        }

        private val WHITESPACE = Regex("\\s+")
    }
}

/**
 * Deterministic RNG for the FX layer (SplitMix64). Deliberately NOT
 * the sim's RNG: presentation randomness must never feed back into
 * the deterministic kernel, and the same seed must reproduce the same
 * particle states bit-for-bit on any machine (integer math only until
 * the final float conversion).
 */
class FxRng(seed: Long) {
    private var state: Long = seed

    fun nextLong(): Long {
        state += GOLDEN
        var z = state
        z = (z xor (z ushr 30)) * MIX1
        z = (z xor (z ushr 27)) * MIX2
        return z xor (z ushr 31)
    }

    /** Uniform float in [0, 1) from the top 24 bits. */
    fun nextFloat(): Float = ((nextLong() ushr 40).toFloat() / 16777216f)

    fun range(min: Float, max: Float): Float = if (min == max) min else min + nextFloat() * (max - min)

    /** A uniform random unit vector (sphere surface). */
    fun unitVector(): Vec3 {
        val z = nextFloat() * 2f - 1f
        val theta = nextFloat() * (2f * Math.PI.toFloat())
        val r = sqrt(maxOf(0f, 1f - z * z))
        return Vec3(r * kotlin.math.cos(theta), r * kotlin.math.sin(theta), z)
    }

    companion object {
        private const val GOLDEN: Long = -0x61C8864680B583EBL // 0x9E3779B97F4A7C15
        private const val MIX1: Long = -0x40A7B892E31B1A47L // 0xBF58476D1CE4E5B9
        private const val MIX2: Long = -0x6BF2B644ECCEEE15L // 0x94D049BB133111EB
    }
}

/**
 * Slice 28: how a template's particles are RENDERED, from its
 * authored Type field — the four values the census found in the
 * corpus (PARTICLE 1052, STREAK 30, VOLUME_PARTICLE 4, DRAWABLE 1).
 * Slice 27 simulated all four as point particles; the render kind
 * is what the presentation layer now branches on.
 */
enum class ParticleRenderKind {
    /** A camera-facing billboard that spins with its angleZ (the PARTICLE default). */
    BILLBOARD,

    /** A ribbon: consecutive particles of one emitter chain into camera-facing segments (STREAK). */
    STREAK,

    /** An expanding volume flare: an unrotated billboard scaled by the particle's growing size (VOLUME_PARTICLE). */
    VOLUME,

    /** Not a particle at all: spawn the named W3D drawable as tumbling debris (DRAWABLE). */
    DRAWABLE;

    companion object {
        fun of(type: String): ParticleRenderKind = when (type.uppercase()) {
            "STREAK" -> STREAK
            "VOLUME_PARTICLE" -> VOLUME
            "DRAWABLE" -> DRAWABLE
            else -> BILLBOARD
        }
    }
}

/** One key of an AlphaN track: alpha lerps between [valueMin]..[valueMax] (sampled per particle) at [frame]. */
class FxAlphaKey(val value: FxRange, val frame: Int)

/** One key of a ColorN track: RGB 0..255 at [frame]. */
class FxColorKey(val r: Int, val g: Int, val b: Int, val frame: Int)

/** `X:a Y:b Z:c` vector field (DriftVelocity, VolLineStart, SlavePosOffset, ...). */
fun parseFxVec3(text: String?): Vec3 {
    if (text == null) return Vec3(0f, 0f, 0f)
    var x = 0f
    var y = 0f
    var z = 0f
    for (tok in text.trim().split(Regex("\\s+"))) {
        val v = tok.substringAfter(':', "").toFloatOrNull() ?: continue
        when (tok.firstOrNull()?.uppercaseChar()) {
            'X' -> x = v
            'Y' -> y = v
            'Z' -> z = v
        }
    }
    return Vec3(x, y, z)
}

/**
 * One retail ParticleSystem template — the full 48-field base schema
 * plus the velocity/volume parameter groups of its declared types.
 * Enum-like fields stay as their authored strings (PARTICLE / STREAK /
 * VOLUME_PARTICLE / DRAWABLE; ADDITIVE / ALPHA / ...; OUTWARD / ORTHO /
 * SPHERICAL / CYLINDRICAL / HEMISPHERICAL; POINT / SPHERE / CYLINDER /
 * LINE / BOX) so unknown retail values survive the round trip.
 */
class ParticleSystemTemplate(
    val name: String,
    val priority: String,
    val isOneShot: Boolean,
    val shader: String,
    val type: String,
    val particleTexture: String,
    val angleZ: FxRange,
    val angularRateZ: FxRange,
    val angularDamping: FxRange,
    val velocityDamping: FxRange,
    /** Assumed sign: positive Gravity accelerates particles toward the ground (-Z). */
    val gravity: Float,
    val lifetime: FxRange,
    /** Frames the SYSTEM emits for; 0 = forever (or, for one-shot systems, a single burst cycle). */
    val systemLifetime: Int,
    val size: FxRange,
    val startSizeRate: FxRange,
    val sizeRate: FxRange,
    val sizeRateDamping: FxRange,
    val alphaKeys: List<FxAlphaKey>,
    val colorKeys: List<FxColorKey>,
    val colorScale: FxRange,
    val burstDelay: FxRange,
    val burstCount: FxRange,
    val initialDelay: FxRange,
    val driftVelocity: Vec3,
    val velocityType: String,
    val velOrtho: Triple<FxRange, FxRange, FxRange>,
    val velOutward: FxRange,
    val velOutwardOther: FxRange,
    val velSpherical: FxRange,
    val velCylindricalRadial: FxRange,
    val velCylindricalNormal: FxRange,
    val velHemispherical: FxRange,
    val volumeType: String,
    val volSphereRadius: Float,
    val volCylinderRadius: Float,
    val volCylinderLength: Float,
    val volLineStart: Vec3,
    val volLineEnd: Vec3,
    val volBoxHalfSize: Vec3,
    val isHollow: Boolean,
    val isGroundAligned: Boolean,
    val isEmitAboveGroundOnly: Boolean,
    val isParticleUpTowardsEmitter: Boolean,
    val windMotion: String,
    /** Chained system emitted alongside every particle of this one (119 templates), or null. */
    val perParticleAttachedSystem: String?,
    /** Chained system emitted at an offset while this one lives (60 templates), or null. */
    val slaveSystem: String?,
    val slavePosOffset: Vec3
) {
    /** Slice 28: the render kind implied by [type] (see [ParticleRenderKind]). */
    val renderKind: ParticleRenderKind get() = ParticleRenderKind.of(type)

    companion object {
        private fun yes(text: String?): Boolean = text?.trim().equals("Yes", ignoreCase = true)

        private fun alphaKey(block: IniBlock, field: String): FxAlphaKey {
            val parts = block.field(field)?.trim()?.split(Regex("\\s+"))?.filter { it.isNotEmpty() }
                ?: return FxAlphaKey(FxRange.ZERO, 0)
            val min = parts.getOrNull(0)?.toFloatOrNull() ?: 0f
            val max = parts.getOrNull(1)?.toFloatOrNull() ?: min
            val frame = parts.getOrNull(2)?.toFloatOrNull()?.toInt() ?: 0
            return FxAlphaKey(FxRange(min, max), frame)
        }

        private fun colorKey(block: IniBlock, field: String): FxColorKey {
            val text = block.field(field) ?: return FxColorKey(0, 0, 0, 0)
            var r = 0
            var g = 0
            var b = 0
            var frame = 0
            val toks = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            for ((i, tok) in toks.withIndex()) {
                if (tok.contains(':')) {
                    val v = tok.substringAfter(':').toIntOrNull() ?: continue
                    when (tok.firstOrNull()?.uppercaseChar()) {
                        'R' -> r = v
                        'G' -> g = v
                        'B' -> b = v
                    }
                } else if (i == toks.lastIndex) {
                    frame = tok.toFloatOrNull()?.toInt() ?: 0
                }
            }
            return FxColorKey(r, g, b, frame)
        }

        /** Build one template from its parsed `ParticleSystem` block. */
        fun fromBlock(block: IniBlock): ParticleSystemTemplate {
            val name = block.name?.trim().orEmpty()
            return ParticleSystemTemplate(
                name = name,
                priority = block.field("Priority")?.trim() ?: "CRITICAL",
                isOneShot = yes(block.field("IsOneShot")),
                shader = block.field("Shader")?.trim() ?: "ALPHA",
                type = block.field("Type")?.trim() ?: "PARTICLE",
                particleTexture = block.field("ParticleName")?.trim() ?: "",
                angleZ = FxRange.parse(block.field("AngleZ")),
                angularRateZ = FxRange.parse(block.field("AngularRateZ")),
                angularDamping = FxRange.parse(block.field("AngularDamping")),
                velocityDamping = FxRange.parse(block.field("VelocityDamping")),
                gravity = block.field("Gravity")?.trim()?.toFloatOrNull() ?: 0f,
                lifetime = FxRange.parse(block.field("Lifetime")),
                systemLifetime = FxRange.parse(block.field("SystemLifetime")).min.toInt(),
                size = FxRange.parse(block.field("Size")),
                startSizeRate = FxRange.parse(block.field("StartSizeRate")),
                sizeRate = FxRange.parse(block.field("SizeRate")),
                sizeRateDamping = FxRange.parse(block.field("SizeRateDamping")),
                alphaKeys = (1..8).map { alphaKey(block, "Alpha$it") },
                colorKeys = (1..8).map { colorKey(block, "Color$it") },
                colorScale = FxRange.parse(block.field("ColorScale")),
                burstDelay = FxRange.parse(block.field("BurstDelay")),
                burstCount = FxRange.parse(block.field("BurstCount")),
                initialDelay = FxRange.parse(block.field("InitialDelay")),
                driftVelocity = parseFxVec3(block.field("DriftVelocity")),
                velocityType = block.field("VelocityType")?.trim() ?: "NONE",
                velOrtho = Triple(
                    FxRange.parse(block.field("VelOrthoX")),
                    FxRange.parse(block.field("VelOrthoY")),
                    FxRange.parse(block.field("VelOrthoZ"))
                ),
                velOutward = FxRange.parse(block.field("VelOutward")),
                velOutwardOther = FxRange.parse(block.field("VelOutwardOther")),
                velSpherical = FxRange.parse(block.field("VelSpherical")),
                velCylindricalRadial = FxRange.parse(block.field("VelCylindricalRadial")),
                velCylindricalNormal = FxRange.parse(block.field("VelCylindricalNormal")),
                velHemispherical = FxRange.parse(block.field("VelHemispherical")),
                volumeType = block.field("VolumeType")?.trim() ?: "POINT",
                volSphereRadius = block.field("VolSphereRadius")?.trim()?.toFloatOrNull() ?: 0f,
                volCylinderRadius = block.field("VolCylinderRadius")?.trim()?.toFloatOrNull() ?: 0f,
                volCylinderLength = block.field("VolCylinderLength")?.trim()?.toFloatOrNull() ?: 0f,
                volLineStart = parseFxVec3(block.field("VolLineStart")),
                volLineEnd = parseFxVec3(block.field("VolLineEnd")),
                volBoxHalfSize = parseFxVec3(block.field("VolBoxHalfSize")),
                isHollow = yes(block.field("IsHollow")),
                isGroundAligned = yes(block.field("IsGroundAligned")),
                isEmitAboveGroundOnly = yes(block.field("IsEmitAboveGroundOnly")),
                isParticleUpTowardsEmitter = yes(block.field("IsParticleUpTowardsEmitter")),
                windMotion = block.field("WindMotion")?.trim() ?: "Unused",
                perParticleAttachedSystem = block.field("PerParticleAttachedSystem")?.trim()?.takeIf { it.isNotEmpty() },
                slaveSystem = block.field("SlaveSystem")?.trim()?.takeIf { it.isNotEmpty() },
                slavePosOffset = parseFxVec3(block.field("SlavePosOffset"))
            )
        }
    }
}

/** The ParticleSystem template database: name (case-insensitive) -> template. */
class ParticleSystemDb private constructor(
    private val byName: Map<String, ParticleSystemTemplate>
) {
    val size: Int get() = byName.size
    val names: Set<String> get() = byName.keys
    fun get(name: String): ParticleSystemTemplate? = byName[name.lowercase()]
    fun contains(name: String): Boolean = byName.containsKey(name.lowercase())

    companion object {
        fun fromDocuments(docs: List<IniDocument>): ParticleSystemDb {
            val out = LinkedHashMap<String, ParticleSystemTemplate>()
            for (doc in docs) {
                for (b in doc.blocks("ParticleSystem")) {
                    val t = ParticleSystemTemplate.fromBlock(b)
                    if (t.name.isNotEmpty()) out[t.name.lowercase()] = t
                }
            }
            return ParticleSystemDb(out)
        }

        /** Load from an extracted-INI directory (the `out/extract` layout's ParticleSystem file). */
        fun load(extractDir: File): ParticleSystemDb {
            val f = extractDir.listFiles { x -> x.isFile && x.name.equals("Data_INI_ParticleSystem.ini", ignoreCase = true) }
                ?.firstOrNull() ?: return ParticleSystemDb(emptyMap())
            return fromDocuments(listOf(IniParser.parse(f.readBytes())))
        }
    }
}
