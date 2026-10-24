package zhe.test

import zhe.ini.IniParser
import zhe.render3d.TemplateModels
import zhe.sim.IniPatchLayer
import zhe.sim.TemplateDb
import java.io.File

/**
 * Stage-4 slice 21: the Community Patch INI layer — classification by
 * role, archive-order application, "last definition wins" shadowing,
 * the empty-document rule (a zero-byte placeholder shadows nothing),
 * and the guarantee that an absent layer reproduces retail exactly.
 * All fixtures are synthetic; the real archive is exercised by
 * PatchCensusProbe and the patched digest probes in build.sh.
 */
fun testPatchLayer() {
    // Parser regression this slice root-caused on the real archive:
    // the patch writes CommandSet bodies FLUSH-LEFT (no indentation).
    // The structural header test ("followed by an End at the same
    // indent ⇒ empty-bodied header") turned the last slot before each
    // End into a phantom block and collapsed a whole file into its
    // first block (28 command sets parsed as 1). A bare numeric key is
    // a slot entry, never a header — pin that here. (The broader first
    // attempt — every unknown '=' line is a field — broke retail:
    // `ConditionState = X` headers inside draw modules reach the
    // structural test precisely because the vocabulary does not list
    // them for every draw class.)
    val flushSets = IniParser.parse(
        "CommandSet SetA\n1 = BtnX\n2 = BtnY\nEnd\nCommandSet SetB\n1 = BtnZ\nEnd\n"
    )
    Check.eq("patch.parser.flushSetCount", 2, flushSets.blocks("CommandSet").size)
    Check.eq(
        "patch.parser.flushSetAFields",
        mapOf("1" to listOf("BtnX"), "2" to listOf("BtnY")),
        flushSets.blocks("CommandSet")[0].fields
    )
    Check.eq(
        "patch.parser.flushSetBFields",
        mapOf("1" to listOf("BtnZ")),
        flushSets.blocks("CommandSet")[1].fields
    )
    val flushObjects = IniParser.parse(
        "Object ObjA\nBuildCost = 5\nEnd\nObject ObjB\nBuildCost = 7\nEnd\n"
    )
    Check.eq("patch.parser.flushObjectCount", 2, flushObjects.blocks("Object").size)
    Check.eq(
        "patch.parser.flushObjectB",
        listOf("7"),
        flushObjects.blocks("Object")[1].fields["buildcost"]
    )
    // The indented retail style is untouched by the guard.
    val indented = IniParser.parse(
        "CommandSet SetA\n  1 = BtnX\nEnd\nCommandSet SetB\n  1 = BtnZ\nEnd\n"
    )
    Check.eq("patch.parser.indentedSetCount", 2, indented.blocks("CommandSet").size)
    // The flush-left collapse was not CommandSet-specific: the patch's
    // SpecialPower.ini is flush-left too, and its last field before
    // each End (an ordinary alphabetic field) phantom-opened the same
    // way — 69 of 79 blocks survived. Unknown '=' lines outside Draw
    // modules are fields; pin the general rule with a field name that
    // exists in no vocabulary.
    val flushPowers = IniParser.parse(
        "SpecialPower PowerA\nEnum = SPECIAL_A\nReloadTime = 1000\nZebraField = 1\nEnd\n" +
            "SpecialPower PowerB\nEnum = SPECIAL_B\nReloadTime = 2000\nEnd\n"
    )
    Check.eq("patch.parser.flushPowerCount", 2, flushPowers.blocks("SpecialPower").size)
    Check.eq(
        "patch.parser.flushPowerAReload",
        listOf("1000"),
        flushPowers.blocks("SpecialPower")[0].fields["reloadtime"]
    )
    // The one genuine '=' sub-header family must keep opening:
    // ConditionState inside a Draw module (retail relies on it — the
    // vocabulary does not list it for every draw class).
    val drawDoc = IniParser.parse(
        "Object ObjX\nDraw = W3DModelDraw ModuleTag_01\nDefaultConditionState\nModel = M1\nEnd\n" +
            "ConditionState = DAMAGED\nModel = M2\nEnd\nEnd\nEnd\n"
    )
    val drawBlock = drawDoc.blocks("Object")[0].children("Draw")[0]
    Check.eq("patch.parser.conditionStateOpens", 1, drawBlock.children("ConditionState").size)
    Check.eq(
        "patch.parser.conditionStateModel",
        "M2",
        drawBlock.children("ConditionState")[0].field("model")
    )

    val dir = File(System.getProperty("java.io.tmpdir"), "zh-patch-test-${System.nanoTime()}")
    dir.mkdirs()
    try {
        File(dir, "Data_INI_Object.ini").writeText(
            """
            Object TestTank
              Side = America
              BuildCost = 900
              BuildTime = 10.0
              KindOf = VEHICLE SELECTABLE
              Body = ActiveBody ModuleTag_01
                MaxHealth = 480.0
              End
              Draw = W3DModelDraw ModuleTag_02
                DefaultConditionState
                  Model = RETAILMODEL
                End
              End
              WeaponSet
                Conditions = None
                Weapon = PRIMARY TestGun
              End
              ArmorSet
                Conditions = NONE
                Armor = TankArmor
              End
              CommandSet = TestTankCommandSet
            End
            Object TestDozer
              Side = America
              BuildCost = 1000
              BuildTime = 5.0
              KindOf = VEHICLE SELECTABLE DOZER
              Body = ActiveBody ModuleTag_01
                MaxHealth = 300.0
              End
              CommandSet = TestDozerCommandSet
            End
            Object TestBuilding
              Side = America
              BuildCost = 500
              BuildTime = 5.0
              KindOf = STRUCTURE SELECTABLE IMMOBILE
              Body = ActiveBody ModuleTag_01
                MaxHealth = 1000.0
              End
            End
            """.trimIndent()
        )
        File(dir, "Data_INI_Weapon.ini").writeText(
            """
            Weapon TestGun
              PrimaryDamage = 60.0
              PrimaryDamageRadius = 5.0
              AttackRange = 100.0
              DelayBetweenShots = 2000
              WeaponSpeed = 300.0
            End
            """.trimIndent()
        )
        File(dir, "Data_INI_Armor.ini").writeText(
            """
            Armor TankArmor
              Armor = DEFAULT 100%
              Armor = SMALL_ARMS 25%
            End
            """.trimIndent()
        )
        File(dir, "Data_INI_CommandSet.ini").writeText(
            """
            CommandSet TestDozerCommandSet
              1 = TestBuildBuildingButton
            End
            CommandSet TestTankCommandSet
            End
            """.trimIndent()
        )
        File(dir, "Data_INI_CommandButton.ini").writeText(
            """
            CommandButton TestBuildBuildingButton
              Command = DOZER_CONSTRUCT
              Object = TestBuilding
            End
            CommandButton TestBuildTankButton
              Command = DOZER_CONSTRUCT
              Object = TestTank
            End
            """.trimIndent()
        )

        val retail = TemplateDb.load(dir)
        Check.eq("patch.retail.tankCost", 900, retail.objectTemplate("TestTank")!!.buildCost)
        Check.eq("patch.retail.gunDamage", 60_000L, retail.objectTemplate("TestTank")!!.weapon!!.damageMilli)
        Check.eq(
            "patch.retail.palette", listOf("TestBuilding"),
            retail.constructions.structuresOf("TestDozer")
        )
        Check.eq(
            "patch.retail.model", "RETAILMODEL",
            TemplateModels.load(dir).baseModelOf("TestTank")!!.modelName
        )

        // ---- the layer: real-archive-shaped entries, in index order ----
        fun ini(text: String) = text.trimIndent().toByteArray()
        val layer = IniPatchLayer.fromEntries(
            listOf(
                // Not a simulation role: counted, never consumed.
                "Data\\INI\\AIData.ini" to ini(
                    """
                    AIDataDefinition
                    End
                    """
                ),
                // Patch Default object: defines a new template and a
                // TestTank cost that the Object/ file must override.
                "Data\\INI\\Default\\Object.ini" to ini(
                    """
                    Object TestTank
                      BuildCost = 555
                    End
                    Object TestPatchBuilding
                      Side = America
                      BuildCost = 42
                      BuildTime = 5.0
                      KindOf = STRUCTURE SELECTABLE IMMOBILE
                      Body = ActiveBody ModuleTag_01
                        MaxHealth = 800.0
                      End
                    End
                    """
                ),
                // Split command sets (the monolith is a 0-byte placeholder).
                "Data\\INI\\CommandSet.ini" to ByteArray(0),
                "Data\\INI\\CommandSet\\AmericaCommandSet.ini" to ini(
                    """
                    CommandSet TestDozerCommandSet
                      1 = TestBuildBuildingButton
                      2 = TestBuildPatchButton
                    End
                    """
                ),
                // Split command buttons, patch-side only.
                "Data\\INI\\CommandButton\\PatchCommandButton.ini" to ini(
                    """
                    CommandButton TestBuildPatchButton
                      Command = DOZER_CONSTRUCT
                      Object = TestPatchBuilding
                    End
                    """
                ),
                // Deep-tree object file: a PARTIAL override in the
                // patch's own style — it redefines the cost and the
                // Draw module only. Body / WeaponSet / ArmorSet /
                // CommandSet must be inherited from the retail block
                // by the engine composition rules (mergeObjectBlocks).
                "Data\\INI\\Object\\Faction\\America\\Unit\\TestTank.ini" to ini(
                    """
                    Object TestTank
                      BuildCost = 1234
                      Draw = W3DModelDraw ModuleTag_02
                        DefaultConditionState
                          Model = PATCHMODEL
                        End
                      End
                    End
                    """
                ),
                // Single-document role with content: replaces retail.
                "Data\\INI\\Weapon.ini" to ini(
                    """
                    Weapon TestGun
                      PrimaryDamage = 99.0
                      PrimaryDamageRadius = 5.0
                      AttackRange = 100.0
                      DelayBetweenShots = 2000
                      WeaponSpeed = 300.0
                    End
                    """
                ),
                // Single-document role WITHOUT content: shadows nothing.
                "Data\\INI\\Armor.ini" to ByteArray(0),
                // Not INI at all: never routed.
                "Data\\INI\\Object\\Faction\\Notes.txt" to ini("hello")
            )
        )

        Check.eq("patch.layer.total", 9, layer.totalIniEntries)
        Check.eq("patch.layer.consumed", 7, layer.consumedIniEntries)
        Check.eq(
            "patch.layer.unconsumed",
            listOf("data\\ini\\aidata.ini", "data\\ini\\object\\faction\\notes.txt"),
            layer.unconsumedEntries
        )
        Check.isTrue("patch.layer.armorEmptyMeansAbsent", layer.armorDoc == null)
        Check.isTrue("patch.layer.weaponPresent", layer.weaponDoc != null)
        Check.eq("patch.layer.objectDocs", 2, layer.objectDocs.size)

        val patched = TemplateDb.load(dir, layer)
        Check.eq("patch.patched.tankCost", 1234, patched.objectTemplate("TestTank")!!.buildCost)
        // Composition proof: the partial patch block declared no Body,
        // yet the merged template keeps the retail health — and its
        // inherited WeaponSet now resolves through the patch's weapon
        // document (99.0 instead of retail 60.0).
        Check.eq("patch.patched.tankHealth", 480_000L, patched.objectTemplate("TestTank")!!.maxHealthMilli)
        Check.eq("patch.patched.gunDamage", 99_000L, patched.objectTemplate("TestTank")!!.weapon!!.damageMilli)
        Check.eq("patch.patched.defaultOnly", 42, patched.objectTemplate("TestPatchBuilding")!!.buildCost)
        Check.eq(
            "patch.patched.palette", listOf("TestBuilding", "TestPatchBuilding"),
            patched.constructions.structuresOf("TestDozer")
        )
        // The empty patch Armor.ini shadowed nothing: retail coefficients stand.
        Check.eq(
            "patch.patched.armorStands", 2500,
            patched.objectTemplate("TestTank")!!.armor.multiplierFor("SMALL_ARMS")
        )
        // TemplateModels sees the same layering.
        val patchedModels = TemplateModels.load(dir, layer.patchObjectDocs)
        Check.eq("patch.patched.model", "PATCHMODEL", patchedModels.baseModelOf("TestTank")!!.modelName)
        Check.eq("patch.patched.family", "Object", patchedModels.familyOf("TestPatchBuilding"))
    } finally {
        dir.deleteRecursively()
    }
}
