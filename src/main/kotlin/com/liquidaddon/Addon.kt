package com.liquidaddon

import com.liquidaddon.modules.ModuleHitFlick
import com.liquidaddon.modules.ModuleHitSelect
import com.liquidaddon.modules.ModuleAimbotAI
import com.liquidaddon.modules.ModuleKillAuraAI
import com.liquidaddon.modules.ModuleBlockHit
import com.liquidaddon.modules.ModuleBowDuelAI
import com.liquidaddon.modules.ModuleAimassist
import com.liquidaddon.modules.ModuleAutoPearlAI
import com.liquidaddon.modules.ModuleJumpReset
import com.liquidaddon.modules.ModuleFakeLagV2
import com.liquidaddon.modules.ModuleDoubleClicks
import com.liquidaddon.modules.ModuleFireballDeflect
import com.liquidaddon.modules.ModuleFireballJumpAI
import com.liquidaddon.modules.ModuleScaffoldLegit
import com.liquidaddon.modules.ModuleTriggerBotNew
import com.liquidaddon.modules.ModuleTriggerBotPlus
import com.liquidaddon.commands.CommandLiquidAddon
import net.ccbluex.liquidbounce.features.addon.LiquidBounceAddon

/**
 * Entry point dell'add-on, dichiarato in fabric.mod.json sotto liquidbounce entrypoint.
 */
class Addon : LiquidBounceAddon() {

    override val categories = listOf(Categories.LIQUIDADDON)

    override fun onInitialize() {
        logger.info("LiquidAddon starting up")

        // Registra i moduli. CommandExample è opzionale — se non c'è il file, commenta la riga sotto
        registerModules(
            ModuleHitFlick, ModuleHitSelect, ModuleAimbotAI, ModuleAimassist, ModuleKillAuraAI, ModuleScaffoldLegit, ModuleFakeLagV2, ModuleTriggerBotNew, ModuleTriggerBotPlus, ModuleJumpReset, ModuleAutoPearlAI, ModuleBlockHit, ModuleFireballDeflect, ModuleDoubleClicks, ModuleFireballJumpAI, ModuleBowDuelAI
        )

        // Telemetria del motore di mira: /liquidaddon ai
        registerCommand(CommandLiquidAddon)

        // Prova a registrare il comando se esiste
        try {
            val cmdClass = Class.forName("com.liquidaddon.commands.CommandExample")
            val instance = cmdClass.getField("INSTANCE").get(null) as net.ccbluex.liquidbounce.features.command.CommandRegistrar
            registerCommand(instance)
        } catch (_: Exception) {
            // Nessun comando, ignora
            try {
                // fallback per chi ha ancora com.example.addon
                val fallback = Class.forName("com.example.addon.commands.CommandExample")
                val inst2 = fallback.getField("INSTANCE").get(null) as net.ccbluex.liquidbounce.features.command.CommandRegistrar
                registerCommand(inst2)
            } catch (_: Exception) {}
        }
    }

    /**
     * Le impostazioni sono state ripristinate dal disco a questo punto.
     */
    override fun onStarted() {
    }

    override fun onStopping() {
        logger.info("LiquidAddon shutting down")
    }

}
