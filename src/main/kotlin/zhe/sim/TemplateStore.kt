package zhe.sim

import zhe.big.BigSource
import zhe.render3d.TemplateModelRef
import zhe.render3d.TemplateModels
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Slice 26: persistent binary cache of the parsed template layer —
 * [TemplateDb] + [TemplateModels] + the Community Patch layer's census
 * counts — so a cold app start restores the resolution instead of
 * re-parsing the INI corpus.
 *
 * Why this exists (the slice-26 load audit, JVM medians on the real
 * retail archives): on a warm match load the INI block — patch-layer
 * parse 2.6 s + TemplateDb 2.8 s + TemplateModels 3.5 s ≈ 8.9 s — was
 * ~59% of the whole load, and ALL of it was repeated work: the same
 * ~550k lines of text parsed into the same tables on every match and
 * every process start. The original engine parses INI once into
 * retained tables; this store is the equivalent move here — parse
 * once, serialize the resolved tables compactly, and key the entry by
 * a fingerprint of everything that feeds the parse (the INI archive's
 * entry table, and the patch archive's entry table when present).
 * Any change invalidates.
 *
 * This is DERIVED DATA ONLY, like [zhe.render3d.SceneCache]: the
 * stored form is a field-for-field transcription of the parsed
 * objects (a test proves the restored database is content-identical
 * to a fresh parse, in both retail and patched configurations), and
 * any read problem — missing file, wrong magic/version, fingerprint
 * mismatch, absurd count, truncation — returns null and the caller
 * falls back to the full parse. Writes are atomic (temp + rename).
 */
object TemplateStore {

    /** The restored template layer: everything a match load needs from the INI corpus. */
    class Loaded(
        val db: TemplateDb,
        val models: TemplateModels,
        /** IniPatchLayer census counts (0 when no patch archive fed the parse). */
        val patchTotalIniEntries: Int,
        val patchConsumedIniEntries: Int
    )

    const val FORMAT_VERSION = 3 // slice 29: + ObjectTemplate generalPowers/refusals, TemplateDb specialPowers (v2: slice 28 sciences/sell)

    private val MAGIC = byteArrayOf(0x5A, 0x48, 0x54, 0x53) // "ZHTS"

    /** Load-side sanity cap: no serialized collection may claim more
     *  entries than this — a corrupt count rejects before allocation. */
    private const val MAX_COUNT = 1_000_000

    /**
     * Fingerprint of everything the template parse consumes: for each
     * INI-bearing archive, its identity plus a digest of its entry
     * table (the [zhe.render3d.SceneCache.sourceFingerprint] rule —
     * index-only, no content reads). Since the parse reads the INI
     * entries directly from the archives (old-port adoption 3), the
     * entry tables are the whole key: any content change to any INI
     * entry moves its offset/size in the table.
     */
    fun fingerprint(inizh: BigSource?, patch: BigSource?): String {
        val md = MessageDigest.getInstance("SHA-256")
        fun put(s: String) = md.update(s.toByteArray(Charsets.UTF_8))
        fun putLong(v: Long) {
            for (i in 7 downTo 0) md.update((v shr (8 * i)).toByte())
        }
        fun foldArchive(tag: String, src: BigSource) {
            put(tag); putLong(src.declaredSize); putLong(src.entries.size.toLong())
            for (e in src.entries) {
                put(e.name); putLong(e.offset); putLong(e.size)
            }
        }
        if (inizh != null) foldArchive("inizh", inizh)
        if (patch != null) foldArchive("patch", patch)
        return md.digest().toHex()
    }

    /** Serialize [loaded] to [file] under [fingerprint], atomically. Throws on I/O failure. */
    fun save(file: File, fingerprint: String, loaded: Loaded) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        DataOutputStream(BufferedOutputStream(FileOutputStream(tmp))).use { out ->
            val w = Writer(out)
            out.write(MAGIC)
            out.writeInt(FORMAT_VERSION)
            out.writeUTF(fingerprint)
            out.writeInt(loaded.patchTotalIniEntries)
            out.writeInt(loaded.patchConsumedIniEntries)
            w.db(loaded.db)
            w.models(loaded.models)
        }
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) {
                tmp.delete()
                throw java.io.IOException("could not move template cache into place: ${file.absolutePath}")
            }
        }
    }

    /**
     * Read a cache entry back. Returns null on ANY problem (see the
     * class doc) — every failure degrades to a fresh parse.
     */
    fun load(file: File, expectedFingerprint: String): Loaded? {
        if (!file.isFile) return null
        return try {
            BufferedInputStream(FileInputStream(file)).use { raw ->
                val inp = DataInputStream(raw)
                val magic = ByteArray(MAGIC.size)
                inp.readFully(magic)
                if (!magic.contentEquals(MAGIC)) return null
                if (inp.readInt() != FORMAT_VERSION) return null
                if (inp.readUTF() != expectedFingerprint) return null
                val r = Reader(inp)
                val total = inp.readInt()
                val consumed = inp.readInt()
                val db = r.db()
                val models = r.models()
                if (raw.read() != -1) return null // trailing garbage
                Loaded(db, models, total, consumed)
            }
        } catch (e: Exception) {
            null
        }
    }

    // ---------------------------------------------------------------
    // Serialization. Field order is the format; writer and reader
    // must stay mirror images. All multi-valued fields write a count
    // first; nullable values write a presence boolean first.
    // ---------------------------------------------------------------

    private class Writer(private val out: DataOutputStream) {

        fun str(s: String?) {
            out.writeBoolean(s != null)
            if (s != null) out.writeUTF(s)
        }

        fun lng(v: Long?) {
            out.writeBoolean(v != null)
            if (v != null) out.writeLong(v)
        }

        fun stringList(list: List<String>) {
            out.writeInt(list.size)
            for (s in list) out.writeUTF(s)
        }

        fun stringMap(map: Map<String, String>) {
            out.writeInt(map.size)
            for ((k, v) in map) { out.writeUTF(k); out.writeUTF(v) }
        }

        fun stringListMap(map: Map<String, List<String>>) {
            out.writeInt(map.size)
            for ((k, v) in map) { out.writeUTF(k); stringList(v) }
        }

        fun weapon(w: WeaponStats) {
            out.writeUTF(w.name)
            out.writeLong(w.damageMilli)
            out.writeLong(w.damageRadiusMilli)
            out.writeLong(w.attackRangeMilli)
            out.writeLong(w.minRangeMilli)
            out.writeUTF(w.damageType)
            out.writeInt(w.delayTicks)
            out.writeLong(w.weaponSpeedMilliPerSec)
            out.writeInt(w.clipSize)
            out.writeInt(w.clipReloadTicks)
            str(w.projectileObjectName)
        }

        fun armor(a: ArmorStats) {
            out.writeUTF(a.name)
            out.writeInt(a.defaultMult)
            out.writeInt(a.byType.size)
            for ((k, v) in a.byType) { out.writeUTF(k); out.writeInt(v) }
        }

        fun superweapon(s: SuperweaponSpec) {
            out.writeUTF(s.kind.name)
            out.writeUTF(s.powerName)
            out.writeInt(s.reloadTicks)
            out.writeUTF(s.damageType)
            out.writeLong(s.damagePerPulseMilli)
            out.writeLong(s.payloadRadiusMilli)
            out.writeInt(s.pulses)
            out.writeInt(s.firingDurationTicks)
            out.writeInt(s.projectiles)
            out.writeInt(s.firstDelayTicks)
            out.writeInt(s.delayBetweenTicks)
            out.writeInt(s.scatterOffsetsMilli.size)
            for ((x, y) in s.scatterOffsetsMilli) { out.writeLong(x); out.writeLong(y) }
            out.writeLong(s.falloffInnerRadiusMilli)
            out.writeLong(s.falloffMinDamageMilli)
        }

        fun obj(o: ObjectTemplate) {
            out.writeUTF(o.name)
            str(o.side)
            out.writeInt(o.buildCost)
            out.writeInt(o.buildTimeTicks)
            out.writeInt(o.energyProduction)
            out.writeInt(o.energyBonus)
            lng(o.geometryMinorRadiusMilli)
            str(o.geometryShape)
            out.writeInt(o.repairPercentPerSecondTenThousandths)
            lng(o.maxHealthMilli)
            out.writeInt(o.kindOf.size)
            for (k in o.kindOf) out.writeUTF(k)
            str(o.weaponName)
            out.writeBoolean(o.weapon != null)
            if (o.weapon != null) weapon(o.weapon)
            str(o.armorName)
            armor(o.armor)
            str(o.locomotorName)
            out.writeLong(o.speedMilliPerSec)
            out.writeLong(o.visionRangeMilli)
            lng(o.geometryMajorRadiusMilli)
            out.writeBoolean(o.supplySpec != null)
            if (o.supplySpec != null) {
                out.writeInt(o.supplySpec.maxBoxes)
                out.writeInt(o.supplySpec.centerDelayTicks)
                out.writeInt(o.supplySpec.warehouseDelayTicksPerBox)
            }
            str(o.commandSetName)
            out.writeBoolean(o.immortal)
            out.writeBoolean(o.superweapon != null)
            if (o.superweapon != null) superweapon(o.superweapon)
            str(o.energyUpgradeName)
            out.writeInt(o.refundValue)
            // Slice 29: General's powers + named refusals.
            out.writeInt(o.generalPowers.size)
            for (p in o.generalPowers) generalPower(p)
            stringMap(o.generalPowerRefusals)
        }

        fun generalPower(p: GeneralPowerSpec) {
            out.writeUTF(p.powerName)
            str(p.requiredScience)
            out.writeInt(p.reloadTicks)
            out.writeBoolean(p.createAtEdgeNearSource)
            out.writeInt(p.variants.size)
            for (v in p.variants) {
                str(v.scienceName)
                generalPowerEffect(v.effect)
            }
        }

        fun generalPowerEffect(e: GeneralPowerEffect) {
            out.writeUTF(e.kind.name)
            str(e.transportName)
            out.writeInt(e.impacts.size)
            for ((w, delay) in e.impacts) { weapon(w); out.writeInt(delay) }
            out.writeInt(e.spawns.size)
            for ((name, n) in e.spawns) { out.writeUTF(name); out.writeInt(n) }
            out.writeLong(e.healAmountMilli)
            out.writeLong(e.healRadiusMilli)
            out.writeInt(e.healKindOf.size)
            for (k in e.healKindOf) out.writeUTF(k)
        }

        fun db(db: TemplateDb) {
            out.writeInt(db.defaultStartingCash)
            out.writeInt(db.valuePerSupplyBox)
            out.writeInt(db.minLowEnergyProductionSpeedTenThousandths)
            out.writeInt(db.maxLowEnergyProductionSpeedTenThousandths)
            out.writeInt(db.lowEnergyPenaltyModifierTenThousandths)
            out.writeLong(db.buildSpeedMilli)
            out.writeLong(db.minDistFromEdgeOfMapForBuildMilli)
            out.writeLong(db.allowedHeightVariationForBuildingMilli)
            out.writeLong(db.supplyBuildBorderMilli)
            stringList(db.notes)
            out.writeInt(db.locomotors.size)
            for ((k, v) in db.locomotors) { out.writeUTF(k); out.writeLong(v) }
            out.writeInt(db.armors.size)
            for ((k, a) in db.armors) { out.writeUTF(k); armor(a) }
            out.writeInt(db.weapons.size)
            for ((k, w) in db.weapons) { out.writeUTF(k); weapon(w) }
            out.writeInt(db.objects.size)
            for ((k, o) in db.objects) { out.writeUTF(k); obj(o) }
            stringListMap(db.productions.productsByFactory)
            stringListMap(db.productions.factoriesByProduct)
            stringListMap(db.constructions.structuresByBuilder)
            stringListMap(db.constructions.buildersByStructure)
            // Research graph.
            out.writeInt(db.research.upgrades.size)
            for ((k, u) in db.research.upgrades) {
                out.writeUTF(k)
                out.writeUTF(u.name)
                str(u.declaredType)
                out.writeInt(u.buildCost)
                out.writeInt(u.buildTimeTicks)
            }
            out.writeInt(db.research.contentsBySet.size)
            for ((k, contents) in db.research.contentsBySet) {
                out.writeUTF(k)
                stringList(contents.first)
                out.writeInt(contents.second.size)
                for (opt in contents.second) {
                    out.writeUTF(opt.upgradeName)
                    out.writeUTF(opt.scope.name)
                }
            }
            out.writeInt(db.research.swapsByObject.size)
            for ((k, swaps) in db.research.swapsByObject) {
                out.writeUTF(k)
                out.writeInt(swaps.size)
                for ((trigger, target) in swaps) { out.writeUTF(trigger); out.writeUTF(target) }
            }
            stringMap(db.research.baseSetByObject)
            // Slice 28: sell percentage + the science catalog.
            out.writeInt(db.sellPercentageTenThousandths)
            out.writeInt(db.sciences.size)
            for ((k, s) in db.sciences) {
                out.writeUTF(k)
                out.writeUTF(s.name)
                out.writeInt(s.purchasePointCost)
                out.writeBoolean(s.grantable)
                stringList(s.prerequisites)
            }
            // Slice 29: the SpecialPower catalog.
            out.writeInt(db.specialPowers.size)
            for ((k, s) in db.specialPowers) {
                out.writeUTF(k)
                out.writeUTF(s.name)
                out.writeLong(s.reloadMs)
                str(s.requiredScience)
            }
        }

        fun models(models: TemplateModels) {
            val data = models.toData()
            out.writeInt(data.ownModel.size)
            for ((k, ref) in data.ownModel) {
                out.writeUTF(k)
                out.writeUTF(ref.modelName)
                out.writeUTF(ref.via)
                str(ref.treeTextureName)
            }
            stringMap(data.reskinBase)
            stringMap(data.families)
            stringMap(data.firstDrawClass)
        }
    }

    private class Reader(private val inp: DataInputStream) {

        private fun count(): Int {
            val n = inp.readInt()
            require(n in 0..MAX_COUNT) { "absurd serialized count: $n" }
            return n
        }

        fun str(): String? = if (inp.readBoolean()) inp.readUTF() else null

        fun lng(): Long? = if (inp.readBoolean()) inp.readLong() else null

        fun stringList(): List<String> {
            val n = count()
            val out = ArrayList<String>(n)
            repeat(n) { out += inp.readUTF() }
            return out
        }

        fun stringMap(): Map<String, String> {
            val n = count()
            val out = LinkedHashMap<String, String>()
            repeat(n) { out[inp.readUTF()] = inp.readUTF() }
            return out
        }

        fun stringListMap(): Map<String, List<String>> {
            val n = count()
            val out = LinkedHashMap<String, List<String>>()
            repeat(n) { out[inp.readUTF()] = stringList() }
            return out
        }

        fun weapon(): WeaponStats = WeaponStats(
            name = inp.readUTF(),
            damageMilli = inp.readLong(),
            damageRadiusMilli = inp.readLong(),
            attackRangeMilli = inp.readLong(),
            minRangeMilli = inp.readLong(),
            damageType = inp.readUTF(),
            delayTicks = inp.readInt(),
            weaponSpeedMilliPerSec = inp.readLong(),
            clipSize = inp.readInt(),
            clipReloadTicks = inp.readInt(),
            projectileObjectName = str()
        )

        fun armor(): ArmorStats {
            val name = inp.readUTF()
            val defaultMult = inp.readInt()
            val n = count()
            val byType = LinkedHashMap<String, Int>()
            repeat(n) { byType[inp.readUTF()] = inp.readInt() }
            return ArmorStats(name, byType, defaultMult)
        }

        fun superweapon(): SuperweaponSpec {
            val kind = SuperweaponKind.valueOf(inp.readUTF())
            val powerName = inp.readUTF()
            val reloadTicks = inp.readInt()
            val damageType = inp.readUTF()
            val damagePerPulse = inp.readLong()
            val payloadRadius = inp.readLong()
            val pulses = inp.readInt()
            val firingDuration = inp.readInt()
            val projectiles = inp.readInt()
            val firstDelay = inp.readInt()
            val delayBetween = inp.readInt()
            val n = count()
            val scatter = ArrayList<Pair<Long, Long>>(n)
            repeat(n) { scatter += inp.readLong() to inp.readLong() }
            return SuperweaponSpec(
                kind = kind,
                powerName = powerName,
                reloadTicks = reloadTicks,
                damageType = damageType,
                damagePerPulseMilli = damagePerPulse,
                payloadRadiusMilli = payloadRadius,
                pulses = pulses,
                firingDurationTicks = firingDuration,
                projectiles = projectiles,
                firstDelayTicks = firstDelay,
                delayBetweenTicks = delayBetween,
                scatterOffsetsMilli = scatter,
                falloffInnerRadiusMilli = inp.readLong(),
                falloffMinDamageMilli = inp.readLong()
            )
        }

        fun obj(): ObjectTemplate {
            val name = inp.readUTF()
            val side = str()
            val buildCost = inp.readInt()
            val buildTimeTicks = inp.readInt()
            val energyProduction = inp.readInt()
            val energyBonus = inp.readInt()
            val geometryMinor = lng()
            val geometryShape = str()
            val repairPct = inp.readInt()
            val maxHealth = lng()
            val kindCount = count()
            val kindOf = LinkedHashSet<String>()
            repeat(kindCount) { kindOf += inp.readUTF() }
            val weaponName = str()
            val weapon = if (inp.readBoolean()) weapon() else null
            val armorName = str()
            val armor = armor()
            val locomotorName = str()
            val speed = inp.readLong()
            val vision = inp.readLong()
            val geometryMajor = lng()
            val supply = if (inp.readBoolean()) SupplySpec(
                inp.readInt(), inp.readInt(), inp.readInt()
            ) else null
            val commandSetName = str()
            val immortal = inp.readBoolean()
            val superweapon = if (inp.readBoolean()) superweapon() else null
            val energyUpgradeName = str()
            val refundValue = inp.readInt()
            // Slice 29: General's powers + named refusals.
            val gpCount = count()
            val gPowers = ArrayList<GeneralPowerSpec>(gpCount)
            repeat(gpCount) { gPowers += generalPower() }
            val gRefusals = stringMap()
            return ObjectTemplate(
                name = name,
                side = side,
                buildCost = buildCost,
                buildTimeTicks = buildTimeTicks,
                energyProduction = energyProduction,
                energyBonus = energyBonus,
                geometryMinorRadiusMilli = geometryMinor,
                geometryShape = geometryShape,
                repairPercentPerSecondTenThousandths = repairPct,
                maxHealthMilli = maxHealth,
                kindOf = kindOf,
                weaponName = weaponName,
                weapon = weapon,
                armorName = armorName,
                armor = armor,
                locomotorName = locomotorName,
                speedMilliPerSec = speed,
                visionRangeMilli = vision,
                geometryMajorRadiusMilli = geometryMajor,
                supplySpec = supply,
                commandSetName = commandSetName,
                immortal = immortal,
                superweapon = superweapon,
                energyUpgradeName = energyUpgradeName,
                refundValue = refundValue,
                generalPowers = gPowers,
                generalPowerRefusals = gRefusals
            )
        }

        fun generalPower(): GeneralPowerSpec {
            val powerName = inp.readUTF()
            val requiredScience = str()
            val reloadTicks = inp.readInt()
            val atEdge = inp.readBoolean()
            val vCount = count()
            val variants = ArrayList<GeneralPowerVariant>(vCount)
            repeat(vCount) {
                variants += GeneralPowerVariant(str(), generalPowerEffect())
            }
            return GeneralPowerSpec(
                powerName = powerName,
                requiredScience = requiredScience,
                reloadTicks = reloadTicks,
                createAtEdgeNearSource = atEdge,
                variants = variants
            )
        }

        fun generalPowerEffect(): GeneralPowerEffect {
            val kind = GeneralPowerKind.valueOf(inp.readUTF())
            val transport = str()
            val iCount = count()
            val impacts = ArrayList<Pair<WeaponStats, Int>>(iCount)
            repeat(iCount) { impacts += weapon() to inp.readInt() }
            val sCount = count()
            val spawns = ArrayList<Pair<String, Int>>(sCount)
            repeat(sCount) { spawns += inp.readUTF() to inp.readInt() }
            val healAmount = inp.readLong()
            val healRadius = inp.readLong()
            val kCount = count()
            val kinds = LinkedHashSet<String>()
            repeat(kCount) { kinds += inp.readUTF() }
            return GeneralPowerEffect(
                kind = kind,
                transportName = transport,
                impacts = impacts,
                spawns = spawns,
                healAmountMilli = healAmount,
                healRadiusMilli = healRadius,
                healKindOf = kinds
            )
        }

        fun db(): TemplateDb {
            val defaultStartingCash = inp.readInt()
            val valuePerSupplyBox = inp.readInt()
            val minLow = inp.readInt()
            val maxLow = inp.readInt()
            val penalty = inp.readInt()
            val buildSpeed = inp.readLong()
            val minDist = inp.readLong()
            val allowedHeight = inp.readLong()
            val supplyBorder = inp.readLong()
            val notes = stringList()
            val locoCount = count()
            val locomotors = LinkedHashMap<String, Long>()
            repeat(locoCount) { locomotors[inp.readUTF()] = inp.readLong() }
            val armorCount = count()
            val armors = LinkedHashMap<String, ArmorStats>()
            repeat(armorCount) { armors[inp.readUTF()] = armor() }
            val weaponCount = count()
            val weapons = LinkedHashMap<String, WeaponStats>()
            repeat(weaponCount) { weapons[inp.readUTF()] = weapon() }
            val objectCount = count()
            val objects = LinkedHashMap<String, ObjectTemplate>()
            repeat(objectCount) { objects[inp.readUTF()] = obj() }
            val productions = ProductionGraph(stringListMap(), stringListMap())
            val constructions = ConstructionGraph(stringListMap(), stringListMap())
            val upgradeCount = count()
            val upgrades = LinkedHashMap<String, UpgradeStats>()
            repeat(upgradeCount) {
                val key = inp.readUTF()
                upgrades[key] = UpgradeStats(inp.readUTF(), str(), inp.readInt(), inp.readInt())
            }
            val contentsCount = count()
            val contentsBySet = LinkedHashMap<String, Pair<List<String>, List<ResearchOption>>>()
            repeat(contentsCount) {
                val key = inp.readUTF()
                val products = stringList()
                val optCount = count()
                val options = ArrayList<ResearchOption>(optCount)
                repeat(optCount) {
                    options += ResearchOption(inp.readUTF(), ResearchScope.valueOf(inp.readUTF()))
                }
                contentsBySet[key] = products to options
            }
            val swapCount = count()
            val swapsByObject = LinkedHashMap<String, List<Pair<String, String>>>()
            repeat(swapCount) {
                val key = inp.readUTF()
                val n = count()
                val swaps = ArrayList<Pair<String, String>>(n)
                repeat(n) { swaps += inp.readUTF() to inp.readUTF() }
                swapsByObject[key] = swaps
            }
            val research = ResearchGraph(upgrades, contentsBySet, swapsByObject, stringMap())
            val sellPct = inp.readInt()
            val scienceCount = count()
            val sciences = LinkedHashMap<String, ScienceStats>()
            repeat(scienceCount) {
                val key = inp.readUTF()
                val sName = inp.readUTF()
                val sCost = inp.readInt()
                val sGrantable = inp.readBoolean()
                sciences[key] = ScienceStats(
                    name = sName,
                    purchasePointCost = sCost,
                    prerequisites = stringList(),
                    grantable = sGrantable
                )
            }
            // Slice 29: the SpecialPower catalog.
            val powerCount = count()
            val specialPowers = LinkedHashMap<String, SpecialPowerStats>()
            repeat(powerCount) {
                val key = inp.readUTF()
                specialPowers[key] = SpecialPowerStats(inp.readUTF(), inp.readLong(), str())
            }
            return TemplateDb.restored(
                objects = objects,
                weapons = weapons,
                armors = armors,
                locomotors = locomotors,
                defaultStartingCash = defaultStartingCash,
                valuePerSupplyBox = valuePerSupplyBox,
                notes = notes,
                productions = productions,
                constructions = constructions,
                research = research,
                minLowEnergyProductionSpeedTenThousandths = minLow,
                maxLowEnergyProductionSpeedTenThousandths = maxLow,
                lowEnergyPenaltyModifierTenThousandths = penalty,
                buildSpeedMilli = buildSpeed,
                minDistFromEdgeOfMapForBuildMilli = minDist,
                allowedHeightVariationForBuildingMilli = allowedHeight,
                supplyBuildBorderMilli = supplyBorder,
                sciences = sciences,
                sellPercentageTenThousandths = sellPct,
                specialPowers = specialPowers
            )
        }

        fun models(): TemplateModels {
            val ownCount = count()
            val ownModel = LinkedHashMap<String, TemplateModelRef>()
            repeat(ownCount) {
                val key = inp.readUTF()
                ownModel[key] = TemplateModelRef(inp.readUTF(), inp.readUTF(), str())
            }
            return TemplateModels.fromData(
                zhe.render3d.TemplateModelsData(ownModel, stringMap(), stringMap(), stringMap())
            )
        }
    }

    private fun ByteArray.toHex(): String {
        val sb = StringBuilder(size * 2)
        for (b in this) {
            val v = b.toInt() and 0xFF
            sb.append(Character.forDigit(v shr 4, 16)).append(Character.forDigit(v and 0xF, 16))
        }
        return sb.toString()
    }
}
