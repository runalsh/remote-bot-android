package com.remotebot.core.common.dispatcher

import com.remotebot.core.common.security.OwnerPairingManager
import com.remotebot.domain.dispatcher.CommandDispatcher
import com.remotebot.domain.dispatcher.CommandHandler
import com.remotebot.domain.model.CommandResult
import com.remotebot.domain.model.CommandSource
import com.remotebot.domain.model.IncomingCommand
import com.remotebot.domain.repository.BotConfigRepository
import java.util.concurrent.ConcurrentHashMap

class DefaultCommandDispatcher(
    private val configRepository: BotConfigRepository,
    private val ownerPairingManager: OwnerPairingManager? = null,
) : CommandDispatcher {
    private val handlers = ConcurrentHashMap<String, CommandHandler>()

    override fun registerHandler(handler: CommandHandler) {
        for (name in handler.commandNames) {
            handlers[name.lowercase()] = handler
        }
    }

    override suspend fun dispatch(command: IncomingCommand): CommandResult {
        val cmdName =
            command.name
                .lowercase()
                .removePrefix("/")
                .substringBefore("@")

        // 1. Source and whitelist verification (Fail-Closed)
        when (command.source) {
            CommandSource.TELEGRAM -> {
                val userId = command.senderId.toLongOrNull()
                if (userId != null &&
                    cmdName == "pair" &&
                    configRepository.config.value.allowedUserIds.isEmpty() &&
                    ownerPairingManager != null
                ) {
                    val providedCode = command.args.firstOrNull()?.trim().orEmpty()
                    if (ownerPairingManager.consumeCode(providedCode)) {
                        configRepository.updateConfig { cfg ->
                            if (cfg.allowedUserIds.isEmpty()) {
                                cfg.copy(allowedUserIds = setOf(userId))
                            } else {
                                cfg
                            }
                        }
                        return CommandResult.Text("Owner paired successfully. Allowed Telegram ID: $userId")
                    }
                }
                if (userId == null || !configRepository.isUserAllowed(userId)) {
                    com.remotebot.core.common.diagnostics.AppDiagnosticsTracker.recordAuthFailure(
                        com.remotebot.domain.model.AuthChannel.TELEGRAM,
                        command.senderId,
                    )
                    val config = configRepository.config.value
                    return if (config.replyUnauthorizedResponseEnabled) {
                        CommandResult.Error("Unauthorized User ID: ${command.senderId}")
                    } else {
                        CommandResult.Acknowledged
                    }
                }
            }
            CommandSource.SMS -> {
                // SMS authorization (valid PIN from any number or trusted sender) is verified at SMS handler level
            }
        }

        // 2. Handler lookup
        val handler = handlers[cmdName] ?: return CommandResult.Error("Unknown command: ${command.name}. Type /help")

        // 3. Execution
        return try {
            handler.execute(command)
        } catch (e: Exception) {
            CommandResult.Error("Execution error ${command.name}: ${e.localizedMessage}")
        }
    }
}
