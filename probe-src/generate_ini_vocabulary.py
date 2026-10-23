#!/usr/bin/env python3
"""Generate src/main/kotlin/zhe/ini/IniVocabulary.kt from rea-fieldparse-tables.json.

Why generated-and-embedded (not runtime JSON loading): the INI parser library
must stay dependency-free (pure Kotlin stdlib, no JSON reader) and must work on
ordinary files without the REA extraction present. The retail FieldParse tables
are build-time data: this script compiles them into a Kotlin source file that
versions with the code. Regenerate with:

    python3 probe-src/generate_ini_vocabulary.py

Classification of a FieldParse record's parser function (fn2name):
  * fn in BLOCK_FNS  -> the name heads a sub-block (retail parser consumes
    lines until a matching End)
  * fn looks like a raw address (0x...) -> UNKNOWN: the name joins neither set,
    so extraction gaps can never veto a real block header
  * any other named fn -> SCALAR field (value parsed from the same line)
"""
import json
import os
import re
import sys
from collections import defaultdict

BASE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

# Parser functions (per rea-fieldparse-tables.json fn2name) that consume a
# sub-block: module slots, sets, sound containers, condition states, turrets,
# FX nuggets, side info, scheme parts, crate entries, persona parts.
BLOCK_FNS = {
    "ThingTemplate::parseModuleName",
    "ThingTemplate::parseArmorTemplateSet",
    "ThingTemplate::parseWeaponTemplateSet",
    "ThingTemplate::parsePrerequisites",
    "ThingTemplate::parsePerUnitSounds",
    "ThingTemplate::parsePerUnitFX",
    "ThingTemplate::parseInheritableModule",
    "ThingTemplate::OverrideableByLikeKind",
    "ThingTemplate::parseAddModule",
    "ThingTemplate::parseRemoveModule",
    "ThingTemplate::parseReplaceModule",
    "W3DModelDrawModuleData::parseConditionState",
    "AIUpdateModuleData::parseTurret",
    "RadiusDecalTemplate::parseRadiusDecalTemplate",
    # NOT AIUpdateModuleData::parseLocomotorSet: that fnptr is reused by
    # ThingTemplate's `Locomotor` field, where it parses the same-line
    # reference `Locomotor = SET_NORMAL <name>` — no bare Locomotor block
    # header exists anywhere in the shipped corpus.
    "CampaignManager::parseMissionPart",
    "AI::parseSideInfo",
    "AI::parseSkirmishBuildList",
    "AI::parseSkillSet",
    "ControlBarSchemeManager::parseImagePart",
    "ControlBarSchemeManager::parseAnimatingPart",
    "SoundFXNugget::parse",
    "ParticleSystemFXNugget::parse",
    "LightPulseFXNugget::parse",
    "ViewShakeFXNugget::parse",
    "TerrainScorchFXNugget::parse",
    "TracerFXNugget::parse",
    "RayEffectFXNugget::parse",
    "FXListAtBonePosFXNugget::parse",
    "ApplyRandomForceNugget::parse",
    "DeliverPayloadNugget::parse",
    "FireWeaponNugget::parse",
    "AttackNugget::parse",
    "GenericObjectCreationNugget::parseObject",
    "GenericObjectCreationNugget::parseDebris",
    "CrateTemplate::parseCrateCreationEntry",
    "ChallengeGenerals::parseGeneralPersona",
    "parseSideSoundsList",
    # NOT parseInitialPayload: corpus usage is assignment-only
    # (`InitialPayload = ChinaInfantryRedguard 8`, a same-line name+count
    # field of TransportContain) — no bare InitialPayload header exists.
    # NOT parseRunwayStrip: it serves FlightDeckBehavior's same-line bone
    # pair fields (`Runway1Takeoff = RunwayStart1 RunwayEnd1`).
}

# Top-level block kind (lowercase INI kind) -> FieldParse table bases whose
# records govern lines directly inside such a block.
KIND_TABLES = {
    "weapon": ["0x948968"],
    "object": ["0x94f9f0"],
    "objectreskin": ["0x94f9f0", "0x9500e0"],
    "armorset": ["0x950200"],
    "particlesystem": ["0x949300"],
    "locomotor": ["0x947ef0"],
    "gamedata": ["0x9441c0"],
    "audioevent": ["0x946150"],
    "dialogevent": ["0x946150"],
    "musictrack": ["0x946150"],
    "commandbutton": ["0x9463a8"],
    "commandmap": ["0x947590"],
    "controlbarresizer": ["0x94e1e8"],
    "evaevent": ["0x94dec0"],
    "mappedimage": ["0x94e628"],
    "road": ["0x94c978"],
    "science": ["0x946ba8"],
    "terrain": ["0x94cb48"],
    "upgrade": ["0x947d28"],
    # no "video": the VideoTemplate table was not part of the REA extraction;
    # Video blocks keep the structural fallback.
    "campaign": ["0x94e498"],
    "mission": ["0x94e508"],
    "fxlist": ["0x948e90"],
    "controlbarscheme": ["0x950d68"],
    "aidata": ["0x947838"],
    "sideinfo": ["0x947b18"],
    "objectcreationlist": ["0x9483a0"],
}

# Nested contexts keyed "parentkind/kind" whose field table differs from the
# same kind at top level (FX nugget payload tables).
PAIR_TABLES = {
    "fxlist/particlesystem": ["0x949190"],
    "fxlist/lightpulse": ["0x949040"],
}

HEX_FN = re.compile(r"^0x[0-9a-fA-F]+$")
NAME_OK = re.compile(r"^[a-z0-9_]+$")


def classify(fn_name):
    if fn_name in BLOCK_FNS:
        return "block"
    if HEX_FN.match(fn_name):
        return "unknown"
    return "scalar"


def table_sets(table, fn2name):
    """(scalar_fields, block_names) for one table; unknown names join neither."""
    fields, blocks = set(), set()
    for rec in table["records"]:
        name = rec["field"].lower()
        cls = classify(rec.get("parser") or fn2name.get(rec["fnptr"], rec["fnptr"]))
        if cls == "block":
            blocks.add(name)
        elif cls == "scalar":
            fields.add(name)
    fields -= blocks  # block wins inside one table
    return fields, blocks


def union_sets(tables, fn2name):
    fields, blocks = set(), set()
    for t in tables:
        f, b = table_sets(t, fn2name)
        fields |= f
        blocks |= b
    fields -= blocks  # block wins across the union
    return fields, blocks


def stem_of(path):
    base = re.split(r"[\\/]", path)[-1]
    return os.path.splitext(base)[0].lower()


def kt_set(names):
    if not names:
        return "emptySet()"
    body = ", ".join('"%s"' % n for n in sorted(names))
    return "setOf(%s)" % body


def kt_map(mapping):
    if not mapping:
        return "emptyMap()"
    lines = []
    for key in sorted(mapping):
        lines.append('        "%s" to %s,' % (key, kt_set(mapping[key])))
    return "mapOf(\n" + "\n".join(lines) + "\n    )"


def main():
    with open(os.path.join(BASE, "rea-fieldparse-tables.json")) as fh:
        data = json.load(fh)
    fn2name = data.get("fn2name", {})
    tables = {t["base"]: t for t in data["tables"]}

    def pick(bases):
        out = []
        for b in bases:
            if b not in tables:
                sys.exit("table %s not found in rea-fieldparse-tables.json" % b)
            out.append(tables[b])
        return out

    kind_fields, kind_blocks = {}, {}
    for kind, bases in list(KIND_TABLES.items()) + list(PAIR_TABLES.items()):
        f, b = union_sets(pick(bases), fn2name)
        kind_fields[kind] = f
        kind_blocks[kind] = b

    # Module-class contexts, keyed two ways:
    #  1. lowercase source-file stem of each table's score-1.0 class candidate
    #     (module classes are looked up by the class name in `Kind = Class Tag`,
    #     which matches the retail source file stem);
    #  2. the dominant `Class::` prefix of the table's record parsers, with a
    #     trailing "ModuleData" stripped — for tables whose class candidate has
    #     no file (e.g. the AIUpdate table, candidate symbol `dataFieldParse`).
    module_tables = defaultdict(list)

    def register(key, table):
        if table not in module_tables[key]:
            module_tables[key].append(table)

    for t in data["tables"]:
        for cand in t.get("class_candidates") or []:
            if cand.get("score") == 1.0 and cand.get("file"):
                register(stem_of(cand["file"]), t)
        prefixes = defaultdict(int)
        for rec in t["records"]:
            parser = rec.get("parser") or ""
            if "::" in parser:
                prefix = parser.split("::", 1)[0]
                if prefix != "INI":
                    prefixes[prefix] += 1
        if prefixes:
            top, count = max(prefixes.items(), key=lambda kv: kv[1])
            if count * 2 >= sum(prefixes.values()):
                register(top.lower(), t)
                if top.lower().endswith("moduledata"):
                    register(top.lower()[:-len("moduledata")], t)
    module_fields, module_blocks = {}, {}
    for stem, ts in module_tables.items():
        f, b = union_sets(ts, fn2name)
        module_fields[stem] = f
        module_blocks[stem] = b
    # The AI update module is assigned as `Behavior = AIUpdateInterface` while
    # its retail source file (and FieldParse tables) are AIUpdate.*.
    if "aiupdate" in module_fields:
        module_fields["aiupdateinterface"] = module_fields["aiupdate"]
        module_blocks["aiupdateinterface"] = module_blocks["aiupdate"]
    # DieModule is the shared base of the death behaviors: its FieldParse
    # table (DeathTypes, VeterancyLevels, ExemptStatus, RequiredStatus) is
    # chained into each derived behavior's parser, so union it in.
    for derived in ("slowdeathbehavior", "instantdeathbehavior"):
        if derived in module_fields and "0x953790" in tables:
            f, b = table_sets(tables["0x953790"], fn2name)
            module_fields[derived] |= f
            module_blocks[derived] |= b
            module_fields[derived] -= module_blocks[derived]

    # Names that are scalar fields in every table they appear in (and never a
    # block opener anywhere): a context-free field veto.
    seen_scalar, seen_block, seen_unknown = set(), set(), set()
    for t in data["tables"]:
        for rec in t["records"]:
            name = rec["field"].lower()
            cls = classify(rec.get("parser") or fn2name.get(rec["fnptr"], rec["fnptr"]))
            if cls == "block":
                seen_block.add(name)
            elif cls == "scalar":
                seen_scalar.add(name)
            else:
                seen_unknown.add(name)
    global_scalar_only = seen_scalar - seen_block - seen_unknown

    all_names = (seen_scalar | seen_block | seen_unknown |
                 set().union(*kind_fields.values(), *module_fields.values()))
    bad = [n for n in all_names if not NAME_OK.match(n)]
    if bad:
        sys.exit("field names unsafe for Kotlin literals: %r" % bad[:10])

    out = []
    out.append("// GENERATED by probe-src/generate_ini_vocabulary.py from")
    out.append("// rea-fieldparse-tables.json (retail FieldParse tables, REA extraction).")
    out.append("// Do not edit by hand; regenerate after updating the tables.")
    out.append("package zhe.ini")
    out.append("")
    out.append("/**")
    out.append(" * Retail INI vocabulary used by [IniParser] for token-driven nesting:")
    out.append(" * which names are scalar fields of a block context and which names head")
    out.append(" * sub-blocks there. Compiled in from the retail FieldParse tables so the")
    out.append(" * parser stays dependency-free and never needs the extraction at runtime.")
    out.append(" * A name whose retail parser could not be resolved joins neither set, so")
    out.append(" * extraction gaps can never veto a genuine block header.")
    out.append(" */")
    out.append("internal object IniVocabulary {")
    out.append("")
    out.append("    /** Scalar field names per block kind (lowercase kind, or \"parent/kind\"). */")
    out.append("    val kindFields: Map<String, Set<String>> = %s" % kt_map(kind_fields))
    out.append("")
    out.append("    /** Sub-block header names per block kind. */")
    out.append("    val kindBlocks: Map<String, Set<String>> = %s" % kt_map(kind_blocks))
    out.append("")
    out.append("    /** Scalar field names per module class (lowercase class name). */")
    out.append("    val moduleFields: Map<String, Set<String>> = %s" % kt_map(module_fields))
    out.append("")
    out.append("    /** Sub-block header names per module class. */")
    out.append("    val moduleBlocks: Map<String, Set<String>> = %s" % kt_map(module_blocks))
    out.append("")
    out.append("    /** Names that are scalar fields in every retail table and never head a block. */")
    out.append("    val globalScalarOnly: Set<String> = %s" % kt_set(global_scalar_only))
    out.append("}")
    out.append("")

    dest = os.path.join(BASE, "src/main/kotlin/zhe/ini/IniVocabulary.kt")
    with open(dest, "w") as fh:
        fh.write("\n".join(out))

    # ---- report + hard expectations -------------------------------------
    print("wrote %s (kind contexts: %d, module contexts: %d, globalScalarOnly: %d)"
          % (dest, len(kind_fields), len(module_fields), len(global_scalar_only)))
    for probe in ("w3dmodeldraw", "w3dlaserdraw", "aiupdateinterface", "slowdeathbehavior"):
        print("  module %-18s fields=%d blocks=%s"
              % (probe, len(module_fields.get(probe, ())), sorted(module_blocks.get(probe, ()))))
    print("  kind object: fields=%d blocks=%s"
          % (len(kind_fields["object"]), sorted(kind_blocks["object"])))
    checks = [
        ("oktochangemodelcolor" in module_fields.get("w3dmodeldraw", ()), "OkToChangeModelColor is a W3DModelDraw field"),
        ("conditionstate" in module_blocks.get("w3dmodeldraw", ()), "ConditionState heads a block in W3DModelDraw"),
        ("tilingscalar" in module_fields.get("w3dlaserdraw", ()), "TilingScalar is a W3DLaserDraw field"),
        ("geometry" in kind_fields["object"], "Geometry is an Object field"),
        ("shadow" in kind_fields["object"], "Shadow is an Object field"),
        ("draw" in kind_blocks["object"] and "behavior" in kind_blocks["object"], "Draw/Behavior head blocks in Object"),
        ("turret" in module_blocks.get("aiupdateinterface", ()), "Turret heads a block in AIUpdateInterface"),
        ("autoacquireenemieswhenidle" in module_fields.get("aiupdateinterface", ()), "AIUpdate table keyed to AIUpdateInterface"),
        ("deathtypes" in module_fields.get("slowdeathbehavior", ()), "DeathTypes is a SlowDeathBehavior field"),
        ("side" in kind_fields["controlbarscheme"], "Side is a ControlBarScheme field"),
        ("imagepart" in kind_blocks["controlbarscheme"], "ImagePart heads a block in ControlBarScheme"),
        ("window" not in global_scalar_only, "Window (unresolved parser) is not a global field veto"),
        ("object" not in global_scalar_only, "Object is not a global field veto"),
        ("armor" not in kind_blocks.get("armorset", ()), "Armor does not head a block inside ArmorSet"),
        ("skillset1" in kind_blocks.get("sideinfo", ()), "SkillSet1 heads a block inside SideInfo"),
        ("attackareadecal" in module_blocks.get("spectregunshipupdate", ()), "AttackAreaDecal heads a block inside SpectreGunshipUpdate"),
        ("attackareadecal" not in global_scalar_only, "AttackAreaDecal is not a global field veto"),
    ]
    failed = [msg for ok, msg in checks if not ok]
    for ok, msg in checks:
        print(("  OK   " if ok else "  FAIL ") + msg)
    if failed:
        sys.exit("vocabulary expectations failed: %r" % failed)


if __name__ == "__main__":
    main()
