package zhe.fx

import zhe.ini.IniBlock
import zhe.ini.IniDocument
import zhe.ini.IniParser
import zhe.w3d.Vec3
import java.io.File

/**
 * Slice 27 (Track A) — FXList templates: the game's effect playlists.
 * One FXList bundles particle systems, sounds, view shakes, light
 * pulses, terrain scorches and tracers that fire together at an event
 * (a weapon's muzzle, a projectile's detonation, an object's death).
 *
 * Census grounding (out/fx-census-slice27.md): 431 FXLists in
 * FXList.ini; sub-block kinds ParticleSystem 864, Sound 319, ViewShake
 * 139, LightPulse 65, TerrainScorch 45, Tracer 18, FXListAtBonePos 5;
 * 470 distinct ParticleSystems referenced. Weapons and objects point
 * here through 25+ field kinds (FireFX 253, DeathFX 1,071,
 * ProjectileDetonationFX 151, ToppleFX 147, BounceFX 135, ...).
 */

/** One `ParticleSystem` entry inside an FXList. */
class FxParticleEntry(
    val systemName: String,
    val offset: Vec3,
    val initialDelayFrames: Float,
    val orientToObject: Boolean,
    val createAtGroundHeight: Boolean,
    val attachToObject: Boolean
)

/** One `LightPulse` entry: a radial light flash that ramps up then decays. */
class FxLightPulseEntry(
    val colorR: Int, val colorG: Int, val colorB: Int,
    val radius: Float,
    val increaseTimeFrames: Float,
    val decreaseTimeFrames: Float
)

/** One `TerrainScorch` entry: a ground scorch mark. */
class FxScorchEntry(val radius: Float, val type: String?)

/** One `ViewShake` entry. */
class FxShakeEntry(val type: String?)

/** One parsed FXList (all entry kinds the census found). */
class FxList(
    val name: String,
    val particles: List<FxParticleEntry>,
    val sounds: List<String>,
    val lightPulses: List<FxLightPulseEntry>,
    val scorches: List<FxScorchEntry>,
    val shakes: List<FxShakeEntry>,
    val tracerNames: List<String>,
    val atBoneLists: List<String>
) {
    companion object {
        private fun yes(text: String?): Boolean = text?.trim().equals("Yes", ignoreCase = true)

        fun fromBlock(block: IniBlock): FxList {
            val particles = ArrayList<FxParticleEntry>()
            val sounds = ArrayList<String>()
            val pulses = ArrayList<FxLightPulseEntry>()
            val scorches = ArrayList<FxScorchEntry>()
            val shakes = ArrayList<FxShakeEntry>()
            val tracers = ArrayList<String>()
            val atBone = ArrayList<String>()
            for (child in block.children) {
                when (child.kind.uppercase()) {
                    "PARTICLESYSTEM" -> {
                        val n = child.field("Name")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                        particles += FxParticleEntry(
                            systemName = n,
                            offset = parseFxVec3(child.field("Offset")),
                            initialDelayFrames = child.field("InitialDelay")?.trim()?.toFloatOrNull() ?: 0f,
                            orientToObject = yes(child.field("OrientToObject")),
                            createAtGroundHeight = yes(child.field("CreateAtGroundHeight")),
                            attachToObject = yes(child.field("AttachToObject"))
                        )
                    }
                    "SOUND" -> child.field("Name")?.trim()?.takeIf { it.isNotEmpty() }?.let { sounds += it }
                    "LIGHTPULSE" -> {
                        val (r, g, b) = parseFxColorTriplet(child.field("Color"))
                        pulses += FxLightPulseEntry(
                            r, g, b,
                            radius = child.field("Radius")?.trim()?.toFloatOrNull() ?: 0f,
                            increaseTimeFrames = child.field("IncreaseTime")?.trim()?.toFloatOrNull() ?: 0f,
                            decreaseTimeFrames = child.field("DecreaseTime")?.trim()?.toFloatOrNull() ?: 0f
                        )
                    }
                    "TERRAINSCORCH" -> scorches += FxScorchEntry(
                        radius = child.field("Radius")?.trim()?.toFloatOrNull() ?: 0f,
                        type = child.field("Type")?.trim()
                    )
                    "VIEWSHAKE" -> shakes += FxShakeEntry(child.field("Type")?.trim())
                    "TRACER" -> child.field("FX")?.trim()?.takeIf { it.isNotEmpty() }?.let { tracers += it }
                        ?: child.field("Name")?.trim()?.takeIf { it.isNotEmpty() }?.let { tracers += it }
                    "FXLISTATBONEPOS" -> child.field("FX")?.trim()?.takeIf { it.isNotEmpty() }?.let { atBone += it }
                        ?: child.field("Name")?.trim()?.takeIf { it.isNotEmpty() }?.let { atBone += it }
                }
            }
            return FxList(
                name = block.name?.trim().orEmpty(),
                particles = particles,
                sounds = sounds,
                lightPulses = pulses,
                scorches = scorches,
                shakes = shakes,
                tracerNames = tracers,
                atBoneLists = atBone
            )
        }

        /** `Color = R:255 G:128 B:0`-style (same encoding as particle ColorN fields). */
        private fun parseFxColorTriplet(text: String?): Triple<Int, Int, Int> {
            if (text == null) return Triple(255, 255, 255)
            var r = 255
            var g = 255
            var b = 255
            for (tok in text.trim().split(Regex("\\s+"))) {
                val v = tok.substringAfter(':', "").toIntOrNull() ?: continue
                when (tok.firstOrNull()?.uppercaseChar()) {
                    'R' -> r = v
                    'G' -> g = v
                    'B' -> b = v
                }
            }
            return Triple(r, g, b)
        }
    }
}

/** The FXList database: name (case-insensitive) -> list. */
class FxListDb private constructor(
    private val byName: Map<String, FxList>
) {
    val size: Int get() = byName.size
    fun get(name: String): FxList? = byName[name.trim().lowercase()]
    fun contains(name: String): Boolean = byName.containsKey(name.trim().lowercase())

    companion object {
        fun fromDocuments(docs: List<IniDocument>): FxListDb {
            val out = LinkedHashMap<String, FxList>()
            for (doc in docs) {
                for (b in doc.blocks("FXList")) {
                    val l = FxList.fromBlock(b)
                    if (l.name.isNotEmpty()) out[l.name.lowercase()] = l
                }
            }
            return FxListDb(out)
        }

        /** Load from an extracted-INI directory (the `out/extract` layout's FXList file). */
        fun load(extractDir: File): FxListDb {
            val f = extractDir.listFiles { x -> x.isFile && x.name.equals("Data_INI_FXList.ini", ignoreCase = true) }
                ?.firstOrNull() ?: return FxListDb(emptyMap())
            return fromDocuments(listOf(IniParser.parse(f.readBytes())))
        }
    }
}

/**
 * FX references carried by Weapon / Object blocks. A reference is any
 * field whose name ends in `FX` (FireFX, DeathFX,
 * ProjectileDetonationFX, ToppleFX, BounceFX, FXHitGround, ...) at any
 * depth of the block (module bodies included) whose value resolves in
 * the FXList db. Values may carry a veterancy prefix
 * (`VeterancyFireFX = HEROIC WeaponFX_...`): every token is tried.
 * `None` values and unresolvable names are ignored — mods and the
 * Community Patch legitimately reference lists this db may not hold.
 */
object FxReferences {

    /** (field name, FXList name) pairs, in document order, duplicates kept. */
    fun scan(block: IniBlock, db: FxListDb): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        fun resolveValue(raw: String): String? {
            for (tok in raw.trim().split(Regex("\\s+"))) {
                if (tok.isEmpty() || tok.equals("None", ignoreCase = true)) continue
                if (db.contains(tok)) return db.get(tok)!!.name
            }
            return null
        }
        fun walk(b: IniBlock) {
            for ((key, values) in b.fields) {
                if (!key.endsWith("fx")) continue
                for (v in values) resolveValue(v)?.let { out += key to it }
            }
            for (c in b.children) walk(c)
        }
        walk(block)
        return out
    }

    /** Just the FXList names [scan] finds, in document order. */
    fun names(block: IniBlock, db: FxListDb): List<String> = scan(block, db).map { it.second }
}
