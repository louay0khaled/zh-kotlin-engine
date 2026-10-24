package zhe.game

import zhe.sim.TemplateDb

/**
 * Slice 18 — one base faction's starting kit, anchored in the real
 * data (census: probe-src/MapCensusProbe.kt over the retail INI set):
 *
 *  - [commandCenterTemplate]: the faction's `*CommandCenter` Object
 *    (AmericaCommandCenter / ChinaCommandCenter / GLACommandCenter —
 *    each $2000 in the data; the GLA "Fake" command center is a decoy
 *    with an empty product list and is NOT a kit).
 *  - [builderTemplate]: the builder the command center itself
 *    produces through the real UNIT_BUILD chain (AmericaVehicleDozer
 *    / ChinaVehicleDozer, $1000; GLAInfantryWorker, $200 — the
 *    worker is also GLA's hauler, DOZER+HARVESTER in its KindOf).
 *  - [supplyTemplate]: the faction's supply structure, which is also
 *    its hauler source in the data (AmericaSupplyCenter produces the
 *    Chinook, ChinaSupplyCenter the Supply Truck, GLASupplyStash
 *    co-produces the Worker) and the structure the session's
 *    auto-haul assist looks up once it stands completed.
 *  - [buildOrder]: the order the builder-mode AI raises the base in.
 *    This list is AI POLICY (like every SkirmishAi threshold — the
 *    game data carries no skirmish build order); every entry is a
 *    member of the builder's real DOZER_CONSTRUCT palette, which
 *    [validate] proves against a loaded DB. America's and GLA's
 *    orders are the slice-17 BuildProbe's, proven to a real
 *    elimination on Dust Devil; China's is the analogous shape
 *    (power → supply → barracks → war factory → powered defense) and
 *    is proven by probe-src/SkirmishProbe.kt.
 *
 * Only the three BASE factions exist here. The nine sub-faction
 * generals (Air Force / Tank / Toxin / ...) field their own object
 * variants and command sets; they are out of scope for this slice,
 * as are their `SupW_*` / `Lazr_*` / `Infn_*` style template
 * families — measured in the slice-17 census, deliberately unused.
 */
data class FactionKit(
    /** Faction id — the value the Object INI's `Side =` field carries. */
    val id: String,
    /** Display label (same word as [id] for the three base factions). */
    val label: String,
    val commandCenterTemplate: String,
    val builderTemplate: String,
    val supplyTemplate: String,
    /** AI build order (policy — see the class doc); every entry must sit in the builder's palette. */
    val buildOrder: List<String>,
    /**
     * Slice 20: the faction's superweapon structure template (the
     * builder AI raises it last when the session opts in; the human
     * raises it through the normal construction palette — it is a
     * member of every faction builder's DOZER_CONSTRUCT palette in
     * the data, which [validate] proves).
     */
    val superweaponTemplate: String = "",
    /**
     * Slice 20: the AI's deterministic research list (policy, like
     * the build order) — upgrade names researched in order once the
     * build order stands. Every entry sits on a structure the build
     * order raises (proven by the slice-20 census; [validate]
     * proves the names exist in the research graph).
     */
    val researchList: List<String> = emptyList()
) {
    /**
     * Data-consistency check against a loaded [db]: returns the list
     * of problems (empty when the kit is exactly what the data says).
     * Proves: the CC exists and is a structure; the builder exists;
     * the CC produces the builder via UNIT_BUILD; every build-order
     * entry exists, is a structure, and sits in the builder's real
     * DOZER_CONSTRUCT palette; the supply template exists and is in
     * the palette too (the AI raises it, the assist looks it up).
     */
    fun validate(db: TemplateDb): List<String> {
        val problems = ArrayList<String>()
        val cc = db.objectTemplate(commandCenterTemplate)
        if (cc == null) {
            problems += "$id: command center $commandCenterTemplate missing"
        } else if (!cc.isStructure) {
            problems += "$id: $commandCenterTemplate is not a structure"
        }
        val builder = db.objectTemplate(builderTemplate)
        if (builder == null) {
            problems += "$id: builder $builderTemplate missing"
        }
        if (cc != null && builder != null) {
            val products = db.productions.productsOf(cc.name)
            if (products.none { it.equals(builderTemplate, ignoreCase = true) }) {
                problems += "$id: ${cc.name} does not produce $builderTemplate (products: $products)"
            }
        }
        val palette = db.constructions.structuresOf(builderTemplate)
        for (name in buildOrder) {
            val t = db.objectTemplate(name)
            if (t == null) {
                problems += "$id: build-order template $name missing"
                continue
            }
            if (!t.isStructure) problems += "$id: build-order template $name is not a structure"
            if (palette.none { it.equals(name, ignoreCase = true) }) {
                problems += "$id: build-order template $name not in ${builderTemplate}'s palette"
            }
        }
        val supply = db.objectTemplate(supplyTemplate)
        if (supply == null) {
            problems += "$id: supply template $supplyTemplate missing"
        } else if (palette.none { it.equals(supplyTemplate, ignoreCase = true) }) {
            problems += "$id: supply template $supplyTemplate not in ${builderTemplate}'s palette"
        }
        // The superweapon is opt-in kit metadata: a kit that does
        // not declare one (synthetic test kits) is not invalid.
        val sw = if (superweaponTemplate.isEmpty()) null else db.objectTemplate(superweaponTemplate)
        if (superweaponTemplate.isNotEmpty() && sw == null) {
            problems += "$id: superweapon template $superweaponTemplate missing"
        } else if (sw != null) {
            if (!sw.isStructure) problems += "$id: $superweaponTemplate is not a structure"
            if (sw.superweapon == null) {
                problems += "$id: $superweaponTemplate carries no resolved superweapon spec"
            }
            if (palette.none { it.equals(superweaponTemplate, ignoreCase = true) }) {
                problems += "$id: superweapon template $superweaponTemplate not in ${builderTemplate}'s palette"
            }
        }
        for (name in researchList) {
            if (db.research.upgrade(name) == null) {
                problems += "$id: research-list upgrade $name missing from the research graph"
            }
        }
        return problems
    }
}

/** The three base factions' starting kits (slice 18; see [FactionKit]). */
object Factions {

    val AMERICA = FactionKit(
        id = "America", label = "America",
        commandCenterTemplate = "AmericaCommandCenter",
        builderTemplate = "AmericaVehicleDozer",
        supplyTemplate = "AmericaSupplyCenter",
        // The slice-17 BuildProbe order, proven from scratch on Dust
        // Devil. (In the ZH data the Chinook is produced by the
        // Supply Center; the Airfield stays in the order as the
        // faction's air arm and a proven step of that match.)
        buildOrder = listOf(
            "AmericaPowerPlant", "AmericaSupplyCenter", "AmericaBarracks",
            "AmericaWarFactory", "AmericaAirfield", "AmericaPatriotBattery"
        ),
        superweaponTemplate = "AmericaParticleCannonUplink",
        // Researched at the PowerPlant (ControlRods — the
        // EnergyBonus link) and the WarFactory (TOW), both in the
        // build order (slice-20 census).
        researchList = listOf(
            "Upgrade_AmericaAdvancedControlRods", "Upgrade_AmericaTOWMissile"
        )
    )

    val CHINA = FactionKit(
        id = "China", label = "China",
        commandCenterTemplate = "ChinaCommandCenter",
        builderTemplate = "ChinaVehicleDozer",
        supplyTemplate = "ChinaSupplyCenter",
        // Analogous shape to America's proven order, all five from
        // the China dozer's real 12-structure palette: the +10 power
        // plant first, the supply center (its Supply Truck source)
        // second, then production, then the POWERED Gattling Cannon
        // (EnergyProduction -3, the Patriot's counterpart).
        buildOrder = listOf(
            "ChinaPowerPlant", "ChinaSupplyCenter", "ChinaBarracks",
            "ChinaWarFactory", "ChinaGattlingCannon"
        ),
        superweaponTemplate = "ChinaNuclearMissileLauncher",
        // Mines sits on the Command Center (and triggers its
        // CommandSetUpgrade swap); ChainGuns on the WarFactory.
        researchList = listOf("Upgrade_ChinaMines", "Upgrade_ChinaChainGuns")
    )

    val GLA = FactionKit(
        id = "GLA", label = "GLA",
        commandCenterTemplate = "GLACommandCenter",
        builderTemplate = "GLAInfantryWorker",
        supplyTemplate = "GLASupplyStash",
        // The slice-17 BuildProbe order, proven from scratch on Dust Devil.
        buildOrder = listOf(
            "GLASupplyStash", "GLABarracks", "GLAArmsDealer", "GLAStingerSite"
        ),
        superweaponTemplate = "GLAScudStorm",
        // The Arms Dealer's one research button (slice-20 census).
        researchList = listOf("Upgrade_GLAScorpionRocket")
    )

    val ALL: List<FactionKit> = listOf(AMERICA, CHINA, GLA)

    /** Case-insensitive lookup by faction id ("America" / "China" / "GLA"). */
    fun byId(id: String): FactionKit? = ALL.firstOrNull { it.id.equals(id, ignoreCase = true) }
}
