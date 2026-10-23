package probe

import zhe.ini.IniParser

/**
 * Regression harness for the token-driven INI tree nesting (IniParser).
 *
 * Each fixture reproduces a layout pattern copied from the shipped INIZH
 * corpus that the old indentation-driven parser misplaced (see
 * out/ini-validation.md §6): module bodies written at their header's own
 * indent, a field followed by a deeper-indented End, flat sound/set blocks
 * whose first field shares the header's indent.
 *
 * Standalone: compile against the stage-1 jar and run.
 *   kotlinc -cp out/stage1.jar probe-src/IniTreeRegression.kt -include-runtime -d out/ini-tree-regression.jar
 *   java -cp out/ini-tree-regression.jar:out/stage1.jar probe.IniTreeRegression
 */
object IniTreeRegression {
    private var checks = 0
    private var failures = 0

    private fun check(name: String, cond: Boolean) {
        checks++
        if (!cond) {
            failures++
            println("FAIL: $name")
        }
    }

    private fun eq(name: String, actual: Any?, expected: Any?) =
        check("$name (expected=$expected actual=$actual)", actual == expected)

    @JvmStatic
    fun main(args: Array<String>) {
        laserDrawSameIndentBody()
        modelDrawSameIndentFirstField()
        nestedObjectTrap()
        emptyModuleAndSlowDeathBody()
        armorSetAndUnitSpecificSounds()
        equalsLessSchemeDialect()
        annotatedEnd()

        if (failures == 0) {
            println("INI TREE REGRESSION PASSED: $checks/$checks checks")
        } else {
            println("INI TREE REGRESSION FAILURES: $failures of $checks checks")
            kotlin.system.exitProcess(1)
        }
    }

    /**
     * AvengerTargetingLaserBeam pattern (Data/INI/Object/WeaponObjects.ini):
     * the whole W3DLaserDraw body sits at the header's own indent. The old
     * parser read the header as a scalar field of the Object, so the module's
     * End closed the Object and the following Object nested inside it.
     */
    private fun laserDrawSameIndentBody() {
        val doc = IniParser.parse(
            """
            Object AvengerTargetingLaserBeam
              Draw = W3DLaserDraw ModuleTag_08
              Texture = EXLaser.tga
              NumBeams = 3
              TilingScalar = 1.0
              End
              Side = America
            End
            Object NextObject
              Side = America
            End
            """.trimIndent()
        )
        eq("laser: two top-level objects", doc.blocks("Object").size, 2)
        val beam = doc.find("Object", "AvengerTargetingLaserBeam") ?: return fail("laser: beam object missing")
        eq("laser: no 'draw' scalar field on the object", beam.field("Draw"), null)
        val draw = beam.child("Draw") ?: return fail("laser: Draw child missing")
        eq("laser: draw class", draw.moduleClass, "W3DLaserDraw")
        eq("laser: draw tag", draw.name, "ModuleTag_08")
        eq("laser: texture field inside draw", draw.field("Texture"), "EXLaser.tga")
        eq("laser: tiling field inside draw", draw.field("TilingScalar"), "1.0")
        eq("laser: field after module End stays on the object", beam.field("Side"), "America")
        check("laser: next object is top-level", doc.find("Object", "NextObject") != null)
    }

    /**
     * W3DModelDraw pattern: body starts at the header's own indent with the
     * bare field `OkToChangeModelColor`, then a deeper ConditionState. The
     * old parser opened a phantom "OkToChangeModelColor" block.
     */
    private fun modelDrawSameIndentFirstField() {
        val doc = IniParser.parse(
            """
            Object TestModelDraw
              Draw = W3DModelDraw ModuleTag_01
              OkToChangeModelColor = Yes
              AnimationsRequirePower = No
                ConditionState
                  Model = TestModel
                End
              End
              Side = America
            End
            """.trimIndent()
        )
        val obj = doc.find("Object", "TestModelDraw") ?: return fail("modeldraw: object missing")
        val draw = obj.child("Draw") ?: return fail("modeldraw: Draw child missing")
        eq("modeldraw: first field is a field of the draw", draw.field("OkToChangeModelColor"), "Yes")
        eq("modeldraw: second field is a field of the draw", draw.field("AnimationsRequirePower"), "No")
        check("modeldraw: no phantom OkToChangeModelColor block", draw.children("OkToChangeModelColor").isEmpty())
        check("modeldraw: no phantom AnimationsRequirePower block", draw.children("AnimationsRequirePower").isEmpty())
        val state = draw.child("ConditionState") ?: return fail("modeldraw: ConditionState missing")
        eq("modeldraw: state holds its model field", state.field("Model"), "TestModel")
        eq("modeldraw: object closed after the draw", obj.field("Side"), "America")
    }

    /**
     * CivilianBuilding.ini pattern: the Object's last field is followed by an
     * End indented DEEPER than the field. The old parser opened a phantom
     * block for the field, the phantom swallowed the End, the Object never
     * closed, and every following Object in the file nested inside it.
     */
    private fun nestedObjectTrap() {
        val doc = IniParser.parse(
            """
            Object TrapOne
              Side = Civilian
              Shadow = SHADOW_VOLUME
                End
            Object TrapTwo
              Side = Civilian
            End
            """.trimIndent()
        )
        eq("trap: both objects are top-level", doc.blocks("Object").size, 2)
        val one = doc.find("Object", "TrapOne") ?: return fail("trap: TrapOne missing")
        eq("trap: shadow is a field, not a block", one.field("Shadow"), "SHADOW_VOLUME")
        check("trap: no phantom Shadow block", one.children("Shadow").isEmpty())
        check("trap: TrapTwo not nested in TrapOne", one.children("Object").isEmpty())
    }

    /**
     * Empty module (header + immediate End) and a SlowDeathBehavior whose
     * body — starting with DeathTypes — sits at the header's own indent.
     */
    private fun emptyModuleAndSlowDeathBody() {
        val doc = IniParser.parse(
            """
            Object TestDeath
              Behavior = DestroyDie ModuleTag_16
              End
              Behavior = SlowDeathBehavior ModuleTag_17
              DeathTypes = ALL
              SinkDelay = 3000
              End
            End
            """.trimIndent()
        )
        val obj = doc.find("Object", "TestDeath") ?: return fail("death: object missing")
        eq("death: two Behavior children", obj.children("Behavior").size, 2)
        val slow = obj.children("Behavior").firstOrNull { it.moduleClass == "SlowDeathBehavior" }
            ?: return fail("death: SlowDeathBehavior missing")
        eq("death: DeathTypes is a field of the behavior", slow.field("DeathTypes"), "ALL")
        eq("death: SinkDelay is a field of the behavior", slow.field("SinkDelay"), "3000")
        check("death: no phantom DeathTypes block", slow.children("DeathTypes").isEmpty())
        val destroy = obj.children("Behavior").firstOrNull { it.moduleClass == "DestroyDie" }
        check("death: empty DestroyDie parsed as a child", destroy != null)
    }

    /**
     * Bare ArmorSet with an indented body, and a bare UnitSpecificSounds
     * whose first field (VoiceGarrison) shares the header's indent — the old
     * parser read the sounds header as a field and let its End close the
     * Object.
     */
    private fun armorSetAndUnitSpecificSounds() {
        val doc = IniParser.parse(
            """
            Object TestSets
              ArmorSet
                Conditions = None
                Armor = DamageArmor
                DamageFX = TankDamageFX
              End
              UnitSpecificSounds
              VoiceGarrison = GUARD_VOICE
              VoiceMove = MOVE_VOICE
              End
              Side = America
            End
            """.trimIndent()
        )
        val obj = doc.find("Object", "TestSets") ?: return fail("sets: object missing")
        val armor = obj.child("ArmorSet") ?: return fail("sets: ArmorSet missing")
        eq("sets: armor field inside the set", armor.field("Armor"), "DamageArmor")
        eq("sets: conditions field inside the set", armor.field("Conditions"), "None")
        val sounds = obj.child("UnitSpecificSounds") ?: return fail("sets: UnitSpecificSounds missing")
        eq("sets: first sound is a field of the sounds block", sounds.field("VoiceGarrison"), "GUARD_VOICE")
        eq("sets: second sound is a field of the sounds block", sounds.field("VoiceMove"), "MOVE_VOICE")
        check("sets: no phantom VoiceGarrison block", sounds.children("VoiceGarrison").isEmpty())
        eq("sets: object field after the sounds block", obj.field("Side"), "America")
        eq("sets: no 'unitspecificsounds' scalar on the object", obj.field("UnitSpecificSounds"), null)
    }

    /** Equals-less UI dialect: bare fields inside a ControlBarScheme. */
    private fun equalsLessSchemeDialect() {
        val doc = IniParser.parse(
            """
            ControlBarScheme TestScheme
              ScreenCreationRes X:800 Y:600
              Side America
                ImagePart
                  Position X:1 Y:2
                End
            End
            """.trimIndent()
        )
        val scheme = doc.find("ControlBarScheme", "TestScheme") ?: return fail("scheme: block missing")
        eq("scheme: bare Side line is a field", scheme.field("Side"), "America")
        check("scheme: no phantom Side block", scheme.children("Side").isEmpty())
        val part = scheme.child("ImagePart") ?: return fail("scheme: ImagePart missing")
        eq("scheme: image part position", part.field("Position"), "X:1 Y:2")
    }

    /**
     * AmericaVehicle.ini pattern: a block closes with an annotated End
     * (`End Upgrade_AmericaHallfireDrone` — a shipped typo). Retail keys on
     * the first token; an exact-match End test leaves the module open and
     * every following block in the file nests one level too deep.
     */
    private fun annotatedEnd() {
        val doc = IniParser.parse(
            """
            Object TestAnnotatedEnd
              Behavior = ObjectCreationUpgrade ModuleTag_19
                UpgradeObject = OCL_Test
                TriggeredBy = Upgrade_Test
              End Upgrade_Test
              Behavior = ProductionUpdate ModuleTag_10
                MaxQueueEntries = 1
              End
            End
            Object AfterAnnotated
              Side = America
            End
            """.trimIndent()
        )
        eq("annotated end: both objects top-level", doc.blocks("Object").size, 2)
        val obj = doc.find("Object", "TestAnnotatedEnd") ?: return fail("annotated end: object missing")
        eq("annotated end: two Behavior children", obj.children("Behavior").size, 2)
        val prod = obj.children("Behavior").firstOrNull { it.moduleClass == "ProductionUpdate" }
            ?: return fail("annotated end: ProductionUpdate missing")
        eq("annotated end: second module holds its field", prod.field("MaxQueueEntries"), "1")
    }

    private fun fail(msg: String) {
        check(msg, false)
    }
}
