package zhe.game

import zhe.gui.CommandBarPage
import zhe.gui.CommandSetResolver
import zhe.gui.ResolvedCommandButton

/**
 * Parity slice (Track B): the traditional in-match control model —
 * selection plus command-bar button presses — expressed against
 * the EXISTING [GameSession] API and nothing else.
 *
 * Traditional flow this models (the retail game's own):
 *  1. click / drag selects your units (shift adds); the primary
 *     (first still-valid selected entity) lends its command set to
 *     the bar;
 *  2. bar buttons act at once (train, research, stop, sell,
 *     queue-cancel, science purchase) or ARM a targeting state
 *     (build, rally point, attack-move, guard, a structure's own
 *     superweapon launch — the buttons whose INI Options carry
 *     NEED_TARGET_POS, plus DOZER_CONSTRUCT, whose placement
 *     ghost is the targeting state), and the next ground click
 *     completes the order;
 *  3. right-click equivalents (move / attack) issue directly on
 *     the current selection.
 *
 * Honesty contract: an intent the session/kernel cannot execute
 * comes back [OrderResult.Unsupported] with the missing capability
 * named — it is NEVER silently mapped onto a different order.
 *
 * Slice 28 closed the original gap set: GUARD (all three kinds,
 * the kernel's [zhe.sim.Order.GuardTo]), SELL
 * ([GameSession.sellStructure]), CANCEL_UNIT_BUILD /
 * CANCEL_UPGRADE ([GameSession.cancelQueueItem] — also what a
 * production-queue slot tap dispatches), PURCHASE_SCIENCE
 * ([GameSession.purchaseScience]) and targeted SPECIAL_POWER
 * buttons whose power is the selected structure's own superweapon
 * spec (armed here, completed through the existing
 * [OrderIntent.LaunchSuperweapon] flow). Slice 29 resolved the
 * command-center General's powers whose ObjectCreationList payloads
 * the kernel can express (delivered bombs, paradrops, the repair
 * burst — see slice29-ocl-census.md): they arm here and complete
 * through [OrderIntent.GeneralPower]. The unsupported set today,
 * each verified against the kernel:
 *  - SPECIAL_POWER buttons whose power the census refused — the
 *    payload needs a system the kernel does not have (shroud/stealth
 *    for Spy Drone and Spy Satellite, a disabled status for Leaflet
 *    Drop, an aircraft strafe/orbit behaviour for the A10 strike
 *    and the Spectre Gunship, …): Unsupported with the census's
 *    named reason, never a substitute effect;
 *  - guarding a specific OBJECT (the retail Guard button ships
 *    NEED_TARGET_POS; its own block comment calls the object
 *    form "legal (thought currently not desired)") — the point
 *    form is the data's shipped form and the one modeled;
 *  - every other command kind (FIRE_WEAPON, EVACUATE,
 *    SWITCH_WEAPON, …): no kernel order corresponds.
 *
 * One more declared gap: [barPage] applies CommandSetUpgrade swaps
 * with the human's PLAYER-scope researched upgrades (published on
 * the snapshot's PlayerView) but an EMPTY entity-upgrade set —
 * EntityView does not publish an entity's OBJECT-scope upgrades,
 * so a swap triggered by an object-scoped upgrade alone will not
 * show until the snapshot grows that field.
 *
 * Presentation state only: this class never advances the sim, adds
 * no randomness and reads no clock, so scripted matches driven
 * through it digest identically (the standing digest gates cover
 * the session underneath; this model is exercised by its own
 * transition tests instead).
 */
class SelectionModel(val session: GameSession) {

    /** One order a UI can ask for, in session terms. */
    sealed interface OrderIntent {
        data class Move(val entityIds: Collection<Int>, val xMilli: Long, val yMilli: Long) : OrderIntent
        data class AttackMove(val entityIds: Collection<Int>, val xMilli: Long, val yMilli: Long) : OrderIntent

        /** Focus attack — see [GameSession.orderAttack] for its attack-move approximation. */
        data class AttackTarget(val entityIds: Collection<Int>, val targetId: Int) : OrderIntent
        data class Stop(val entityIds: Collection<Int>) : OrderIntent
        data class Build(val builderId: Int, val templateName: String, val xMilli: Long, val yMilli: Long) : OrderIntent
        data class Produce(val factoryId: Int, val templateName: String) : OrderIntent
        data class Research(val factoryId: Int, val upgradeName: String) : OrderIntent
        data class SetRally(val factoryId: Int, val xMilli: Long, val yMilli: Long) : OrderIntent
        data class Repair(val builderId: Int, val structureId: Int) : OrderIntent
        data class CancelConstruction(val siteId: Int) : OrderIntent
        data class LaunchSuperweapon(val structureId: Int, val xMilli: Long, val yMilli: Long) : OrderIntent

        /** Launch a command-center General's power (slice 29) — see [GameSession.orderGeneralPower]. */
        data class GeneralPower(
            val structureId: Int, val powerName: String, val xMilli: Long, val yMilli: Long
        ) : OrderIntent

        /**
         * Guard the anchor point — see [zhe.sim.Order.GuardTo] for
         * the stance semantics. [pursue] false = the
         * GUARD_WITHOUT_PURSUIT button; [flyingOnly] = the
         * GUARD_FLYING_UNITS_ONLY button.
         */
        data class Guard(
            val entityIds: Collection<Int>,
            val xMilli: Long,
            val yMilli: Long,
            val pursue: Boolean = true,
            val flyingOnly: Boolean = false
        ) : OrderIntent

        /** Sell a completed own structure; the refund rides on the Applied detail. */
        data class Sell(val entityId: Int) : OrderIntent

        /** Cancel one queued production/research item at a factory; the refund rides on the Applied detail. */
        data class CancelQueueItem(val factoryId: Int, val queueIndex: Int) : OrderIntent

        /** Buy a science with science points (Science.ini rules via the session). */
        data class PurchaseScience(val scienceName: String) : OrderIntent
    }

    /** The outcome of issuing an [OrderIntent]. */
    sealed interface OrderResult {
        /** The session accepted the order; [accepted] = units ordered / items enqueued (1 for single-target orders). */
        data class Applied(val accepted: Int, val detail: String = "") : OrderResult

        /** The session refused a modeled order (ownership, funds, pairing, placement, readiness). */
        data class Rejected(val reason: String) : OrderResult

        /** The order kind is real in the data but the session/kernel has no path for it — see the class doc. */
        data class Unsupported(val reason: String) : OrderResult
    }

    /** The outcome of pressing one command-bar button. */
    sealed interface PressResult {
        data class Applied(val result: OrderResult.Applied) : PressResult

        /** The button armed a targeting state; the next [issueTarget] completes it. */
        data class Armed(val buttonName: String) : PressResult
        data class Rejected(val reason: String) : PressResult
        data class Unsupported(val buttonName: String, val reason: String) : PressResult
    }

    /** Current selection, in the order entities were added; ids only — validity is snapshot-checked. */
    var selectedIds: List<Int> = emptyList()
        private set

    /** The button whose targeting state is armed, with the primary it was armed for. */
    var pendingButton: ResolvedCommandButton? = null
        private set
    private var pendingPrimaryId: Int = -1

    val hasPendingTarget: Boolean get() = pendingButton != null

    // ------------------------------------------------------------ selection

    /**
     * Replace (or with [additive], extend) the selection from a
     * snapshot: only entities the snapshot marks selectable (alive,
     * human-owned) can enter it — the same rule the renderer uses.
     * Order follows [ids]; duplicates collapse.
     */
    fun select(snapshot: GameSession.GameSnapshot, ids: Collection<Int>, additive: Boolean = false) {
        val valid = snapshot.entities.filter { it.selectable }.map { it.id }.toSet()
        val fresh = ids.filter { it in valid }.distinct()
        selectedIds = if (additive) (selectedIds.filter { it in valid } + fresh.filter { it !in selectedIds })
        else fresh
        if (pendingPrimaryId >= 0 && pendingPrimaryId !in selectedIds) cancelPending()
    }

    fun selectSingle(snapshot: GameSession.GameSnapshot, id: Int) = select(snapshot, listOf(id))

    /** Traditional double-click: select every selectable entity of [templateName] in the snapshot. */
    fun selectAllOfType(snapshot: GameSession.GameSnapshot, templateName: String, additive: Boolean = false) {
        val ids = snapshot.entities
            .filter { it.selectable && it.templateName.equals(templateName, ignoreCase = true) }
            .map { it.id }
        select(snapshot, ids, additive)
    }

    fun clearSelection() {
        selectedIds = emptyList()
        cancelPending()
    }

    /** Drop selected ids the snapshot no longer shows as selectable (dead / captured). */
    fun prune(snapshot: GameSession.GameSnapshot) {
        val valid = snapshot.entities.filter { it.selectable }.map { it.id }.toSet()
        selectedIds = selectedIds.filter { it in valid }
        if (pendingPrimaryId >= 0 && pendingPrimaryId !in selectedIds) cancelPending()
    }

    /** The primary entity view: the first selected id still selectable in [snapshot], or null. */
    fun primary(snapshot: GameSession.GameSnapshot): GameSession.EntityView? {
        val byId = snapshot.entities.associateBy { it.id }
        return selectedIds.firstNotNullOfOrNull { id -> byId[id]?.takeIf { it.selectable } }
    }

    /**
     * The command bar of the current primary, upgrade swaps applied
     * (see the class doc for the object-scope caveat), or null when
     * nothing is selected or the primary's template has no set.
     */
    fun barPage(
        resolver: CommandSetResolver,
        snapshot: GameSession.GameSnapshot
    ): CommandBarPage? {
        val p = primary(snapshot) ?: return null
        return resolver.resolveEffective(
            p.templateName,
            entityUpgrades = emptySet(),
            playerUpgrades = snapshot.human.researchedUpgrades
        )
    }

    // ------------------------------------------------------------ direct orders (right-click equivalents)

    fun orderMoveSelected(xMilli: Long, yMilli: Long): OrderResult =
        issue(OrderIntent.Move(selectedIds, xMilli, yMilli))

    fun orderAttackMoveSelected(xMilli: Long, yMilli: Long): OrderResult =
        issue(OrderIntent.AttackMove(selectedIds, xMilli, yMilli))

    fun orderAttackSelected(targetId: Int): OrderResult =
        issue(OrderIntent.AttackTarget(selectedIds, targetId))

    fun orderStopSelected(): OrderResult = issue(OrderIntent.Stop(selectedIds))

    /** Guard order for the current selection at a point (slice 28). */
    fun orderGuardSelected(
        xMilli: Long, yMilli: Long, pursue: Boolean = true, flyingOnly: Boolean = false
    ): OrderResult = issue(OrderIntent.Guard(selectedIds, xMilli, yMilli, pursue, flyingOnly))

    /** Issue any intent against the session. Unsupported kinds never reach the session. */
    fun issue(intent: OrderIntent): OrderResult = when (intent) {
        is OrderIntent.Move -> counted(intent.entityIds.size) {
            session.orderMove(intent.entityIds, intent.xMilli, intent.yMilli)
        }
        is OrderIntent.AttackMove -> counted(intent.entityIds.size) {
            session.orderAttackMove(intent.entityIds, intent.xMilli, intent.yMilli)
        }
        is OrderIntent.AttackTarget -> {
            val n = session.orderAttack(intent.entityIds, intent.targetId)
            if (n > 0) OrderResult.Applied(n)
            else OrderResult.Rejected("target is not a live enemy")
        }
        is OrderIntent.Stop -> counted(intent.entityIds.size) {
            session.orderStop(intent.entityIds)
        }
        is OrderIntent.Build -> {
            val reason = session.orderBuild(intent.builderId, intent.templateName, intent.xMilli, intent.yMilli)
            if (reason == null) OrderResult.Applied(1) else OrderResult.Rejected(reason)
        }
        is OrderIntent.Produce ->
            if (session.enqueueProduction(intent.factoryId, intent.templateName)) {
                OrderResult.Applied(1)
            } else {
                OrderResult.Rejected("production refused (not your factory, wrong product, or insufficient funds)")
            }
        is OrderIntent.Research ->
            if (session.enqueueResearch(intent.factoryId, intent.upgradeName)) {
                OrderResult.Applied(1)
            } else {
                OrderResult.Rejected("research refused (not your factory, unknown upgrade, or insufficient funds)")
            }
        is OrderIntent.SetRally ->
            if (session.setRallyPoint(intent.factoryId, intent.xMilli, intent.yMilli)) {
                OrderResult.Applied(1)
            } else {
                OrderResult.Rejected("not your factory")
            }
        is OrderIntent.Repair -> {
            val reason = session.orderRepair(intent.builderId, intent.structureId)
            if (reason == null) OrderResult.Applied(1) else OrderResult.Rejected(reason)
        }
        is OrderIntent.CancelConstruction ->
            if (session.orderCancelConstruction(intent.siteId)) {
                OrderResult.Applied(1)
            } else {
                OrderResult.Rejected("not your construction site")
            }
        is OrderIntent.LaunchSuperweapon ->
            if (session.orderLaunchSuperweapon(intent.structureId, intent.xMilli, intent.yMilli)) {
                OrderResult.Applied(1)
            } else {
                OrderResult.Rejected("not your superweapon, unfinished, or not charged")
            }
        is OrderIntent.GeneralPower ->
            if (session.orderGeneralPower(intent.structureId, intent.powerName, intent.xMilli, intent.yMilli)) {
                OrderResult.Applied(1)
            } else {
                OrderResult.Rejected(
                    "general's power ${intent.powerName}: not your carrier, " +
                        "its science is not owned, or its timer is not charged"
                )
            }
        is OrderIntent.Guard -> counted(intent.entityIds.size) {
            session.orderGuard(
                intent.entityIds, intent.xMilli, intent.yMilli,
                pursue = intent.pursue, flyingOnly = intent.flyingOnly
            )
        }
        is OrderIntent.Sell -> {
            val refund = session.sellStructure(intent.entityId)
            if (refund >= 0) OrderResult.Applied(1, "refund $refund")
            else OrderResult.Rejected("not your completed structure (a construction site is cancelled, not sold)")
        }
        is OrderIntent.CancelQueueItem -> {
            val refund = session.cancelQueueItem(intent.factoryId, intent.queueIndex)
            if (refund >= 0) OrderResult.Applied(1, "refund $refund")
            else OrderResult.Rejected("no queued item at that slot of your factory")
        }
        is OrderIntent.PurchaseScience -> {
            val reason = session.purchaseScience(intent.scienceName)
            if (reason == null) OrderResult.Applied(1) else OrderResult.Rejected(reason)
        }
    }

    private fun counted(requested: Int, run: () -> Int): OrderResult {
        val n = run()
        return if (n > 0) OrderResult.Applied(n)
        else OrderResult.Rejected("no orderable units in the selection ($requested requested)")
    }

    // ------------------------------------------------------------ command-bar presses

    /**
     * Press one resolved bar button for the current selection.
     * Immediate buttons dispatch now; targeting buttons arm
     * [pendingButton] and complete on [issueTarget]. The primary
     * is re-read from [snapshot] — a press with no valid primary is
     * rejected for every button kind that needs one.
     */
    fun pressButton(button: ResolvedCommandButton, snapshot: GameSession.GameSnapshot): PressResult {
        val def = button.def
        val kind = def.command.uppercase()
        val primary = primary(snapshot)
        fun unsupported(reason: String): PressResult = PressResult.Unsupported(def.name, reason)
        fun needPrimary(): GameSession.EntityView? = primary
        return when (kind) {
            "UNIT_BUILD" -> {
                val p = needPrimary() ?: return PressResult.Rejected("nothing selected")
                val target = def.objectName
                    ?: return PressResult.Rejected("${def.name} names no object")
                val products = session.productsOf(p.id)
                if (products.none { it.name.equals(target, ignoreCase = true) }) {
                    return PressResult.Rejected("${p.templateName} cannot produce $target")
                }
                when (val r = issue(OrderIntent.Produce(p.id, target))) {
                    is OrderResult.Applied -> PressResult.Applied(r)
                    is OrderResult.Rejected -> PressResult.Rejected(r.reason)
                    is OrderResult.Unsupported -> unsupported(r.reason)
                }
            }
            "DOZER_CONSTRUCT" -> {
                val p = needPrimary() ?: return PressResult.Rejected("nothing selected")
                val target = def.objectName
                    ?: return PressResult.Rejected("${def.name} names no object")
                val palette = session.buildableStructures(p.id)
                if (palette.none { it.name.equals(target, ignoreCase = true) }) {
                    return PressResult.Rejected("${p.templateName} cannot raise $target")
                }
                arm(button, p.id)
                PressResult.Armed(def.name)
            }
            "DOZER_CONSTRUCT_CANCEL" -> {
                val p = needPrimary() ?: return PressResult.Rejected("nothing selected")
                if (p.constructionPermille in 0..999) {
                    when (val r = issue(OrderIntent.CancelConstruction(p.id))) {
                        is OrderResult.Applied -> PressResult.Applied(r)
                        is OrderResult.Rejected -> PressResult.Rejected(r.reason)
                        is OrderResult.Unsupported -> unsupported(r.reason)
                    }
                } else {
                    unsupported("cancelling a builder's site via its builder is not exposed by GameSession")
                }
            }
            "PLAYER_UPGRADE", "OBJECT_UPGRADE" -> {
                val p = needPrimary() ?: return PressResult.Rejected("nothing selected")
                val upgrade = def.upgradeName
                    ?: return PressResult.Rejected("${def.name} names no upgrade")
                when (val r = issue(OrderIntent.Research(p.id, upgrade))) {
                    is OrderResult.Applied -> PressResult.Applied(r)
                    is OrderResult.Rejected -> PressResult.Rejected(r.reason)
                    is OrderResult.Unsupported -> unsupported(r.reason)
                }
            }
            "SET_RALLY_POINT" -> {
                val p = needPrimary() ?: return PressResult.Rejected("nothing selected")
                if (!p.isStructure) return PressResult.Rejected("rally points belong to structures")
                arm(button, p.id)
                PressResult.Armed(def.name)
            }
            "ATTACK_MOVE" -> {
                if (selectedIds.isEmpty()) return PressResult.Rejected("nothing selected")
                arm(button, primary?.id ?: selectedIds.first())
                PressResult.Armed(def.name)
            }
            "STOP" -> when (val r = issue(OrderIntent.Stop(selectedIds))) {
                is OrderResult.Applied -> PressResult.Applied(r)
                is OrderResult.Rejected -> PressResult.Rejected(r.reason)
                is OrderResult.Unsupported -> unsupported(r.reason)
            }
            "GUARD", "GUARD_WITHOUT_PURSUIT", "GUARD_FLYING_UNITS_ONLY" -> {
                // All three retail buttons carry NEED_TARGET_POS:
                // the press arms, the next ground click anchors.
                if (selectedIds.isEmpty()) return PressResult.Rejected("nothing selected")
                arm(button, primary?.id ?: selectedIds.first())
                PressResult.Armed(def.name)
            }
            "SELL" -> {
                val p = needPrimary() ?: return PressResult.Rejected("nothing selected")
                if (!p.isStructure) return PressResult.Rejected("only a structure can be sold")
                when (val r = issue(OrderIntent.Sell(p.id))) {
                    is OrderResult.Applied -> PressResult.Applied(r)
                    is OrderResult.Rejected -> PressResult.Rejected(r.reason)
                    is OrderResult.Unsupported -> unsupported(r.reason)
                }
            }
            "CANCEL_UNIT_BUILD", "CANCEL_UPGRADE" -> {
                // The retail cancel buttons sit on ONE queue slot;
                // as a bar press they cancel the primary factory's
                // first queued item OF THE BUTTON'S KIND (the queue
                // slot tap in the app cancels by exact index — see
                // OrderIntent.CancelQueueItem). Nothing of the kind
                // queued is a refusal, never a substitute cancel.
                val p = needPrimary() ?: return PressResult.Rejected("nothing selected")
                val queue = session.factoryQueue(p.id)
                val wantResearch = kind == "CANCEL_UPGRADE"
                val index = queue.indexOfFirst { it.isResearch == wantResearch }
                if (index < 0) {
                    return PressResult.Rejected(
                        if (wantResearch) "no research is queued at ${p.templateName}"
                        else "no unit is queued at ${p.templateName}"
                    )
                }
                when (val r = issue(OrderIntent.CancelQueueItem(p.id, index))) {
                    is OrderResult.Applied -> PressResult.Applied(r)
                    is OrderResult.Rejected -> PressResult.Rejected(r.reason)
                    is OrderResult.Unsupported -> unsupported(r.reason)
                }
            }
            "PURCHASE_SCIENCE" -> {
                if (primary == null) return PressResult.Rejected("nothing selected")
                val science = def.scienceName
                    ?: return PressResult.Rejected("${def.name} names no science")
                when (val r = issue(OrderIntent.PurchaseScience(science))) {
                    is OrderResult.Applied -> PressResult.Applied(r)
                    is OrderResult.Rejected -> PressResult.Rejected(r.reason)
                    is OrderResult.Unsupported -> unsupported(r.reason)
                }
            }
            "SPECIAL_POWER", "SPECIAL_POWER_FROM_SHORTCUT",
            "SPECIAL_POWER_CONSTRUCT", "SPECIAL_POWER_CONSTRUCT_FROM_SHORTCUT" -> {
                // Slice 28: a targeted power launches through the
                // existing superweapon flow when — and only when —
                // the button's power IS the selected structure's
                // own resolved spec (the slice-20 chain: the
                // Particle Cannon / SCUD Storm / Nuclear Missile
                // launch buttons name exactly their structure's
                // SpecialPowerTemplate).
                // Slice 29: otherwise the button may name one of the
                // primary's resolved General's powers (the OCL census
                // in slice29-ocl-census.md) — it arms the same way and
                // completes through OrderIntent.GeneralPower. A power
                // the census refused arms nothing and stays
                // Unsupported WITH ITS NAMED REASON; a power this
                // structure does not carry at all is Unsupported as
                // before.
                val p = needPrimary() ?: return PressResult.Rejected("nothing selected")
                val power = def.specialPowerName
                val own = session.superweaponPowerName(p.id)
                when {
                    power == null ->
                        PressResult.Rejected("${def.name} names no special power")
                    own != null && own.equals(power, ignoreCase = true) -> {
                        arm(button, p.id)
                        PressResult.Armed(def.name)
                    }
                    else -> {
                        val view = session.generalPowerView(p.id, power)
                        when {
                            view == null -> unsupported(
                                "power $power is not a power the selected structure " +
                                    "carries (only its own superweapon and its resolved " +
                                    "General's powers launch from it)"
                            )
                            !view.resolved -> unsupported(
                                "power $power cannot be delivered: ${view.refusalReason}"
                            )
                            else -> {
                                arm(button, p.id)
                                PressResult.Armed(def.name)
                            }
                        }
                    }
                }
            }
            else -> unsupported("command kind '$kind' is not modeled by GameSession")
        }
    }

    /**
     * Complete an armed targeting button with a ground click.
     * The pending state always clears — a refused placement does
     * not leave a stale ghost armed (retail keeps the ghost; the
     * session's validate-then-order is one-shot, and the UI can
     * re-press — a declared simplification, not a silent one).
     */
    fun issueTarget(xMilli: Long, yMilli: Long): OrderResult {
        val button = pendingButton
            ?: return OrderResult.Rejected("no targeting button is armed")
        val def = button.def
        val primaryId = pendingPrimaryId
        cancelPending()
        return when (def.command.uppercase()) {
            "DOZER_CONSTRUCT" -> {
                val target = def.objectName
                    ?: return OrderResult.Rejected("${def.name} names no object")
                issue(OrderIntent.Build(primaryId, target, xMilli, yMilli))
            }
            "SET_RALLY_POINT" -> issue(OrderIntent.SetRally(primaryId, xMilli, yMilli))
            "ATTACK_MOVE" -> issue(OrderIntent.AttackMove(selectedIds, xMilli, yMilli))
            "GUARD" -> issue(OrderIntent.Guard(selectedIds, xMilli, yMilli))
            "GUARD_WITHOUT_PURSUIT" ->
                issue(OrderIntent.Guard(selectedIds, xMilli, yMilli, pursue = false))
            "GUARD_FLYING_UNITS_ONLY" ->
                issue(OrderIntent.Guard(selectedIds, xMilli, yMilli, flyingOnly = true))
            "SPECIAL_POWER", "SPECIAL_POWER_FROM_SHORTCUT",
            "SPECIAL_POWER_CONSTRUCT", "SPECIAL_POWER_CONSTRUCT_FROM_SHORTCUT" -> {
                // The armed button names the power: the structure's
                // own superweapon launches through the slice-20 flow;
                // anything else the press armed is one of the
                // structure's resolved General's powers (slice 29).
                val power = def.specialPowerName
                val own = session.superweaponPowerName(primaryId)
                when {
                    power == null ->
                        OrderResult.Rejected("${def.name} names no special power")
                    own != null && own.equals(power, ignoreCase = true) ->
                        issue(OrderIntent.LaunchSuperweapon(primaryId, xMilli, yMilli))
                    else -> issue(OrderIntent.GeneralPower(primaryId, power, xMilli, yMilli))
                }
            }
            else -> OrderResult.Unsupported("button ${def.name} does not take a ground target in this model")
        }
    }

    fun cancelPending() {
        pendingButton = null
        pendingPrimaryId = -1
    }

    private fun arm(button: ResolvedCommandButton, primaryId: Int) {
        pendingButton = button
        pendingPrimaryId = primaryId
    }
}
