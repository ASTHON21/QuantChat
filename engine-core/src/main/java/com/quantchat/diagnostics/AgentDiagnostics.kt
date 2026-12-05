package com.quantchat.diagnostics

/**
 * Shared correlation context for multi-agent workflows.
 * All lifecycle, handoff, tool, search, retry, timeout, and cancellation steps
 * share [workflowId] (mapped to [DiagnosticEvent.operationId]) so the entire agent run
 * is queryable as a single timeline via [DiagnosticController.getOperationTimeline].
 */
data class AgentWorkflowContext(
    val workflowId: String,
    val agentId: String,
    val workflowName: String,
    val parentWorkflowId: String? = null,
    val operationContext: DiagnosticOperationContext
)

/**
 * Backend-independent Multi-Agent diagnostics contract prepared in P8-C.
 *
 * NOTE: The multi-agent runtime itself is not yet active in the app; this tracker provides
 * the verified event correlation contract for when agents are launched, while keeping
 * [DiagnosticSubsystem.AGENT_MANAGER] honestly reported as NOT_AVAILABLE until the runtime exists.
 */
class AgentDiagnosticTracker(
    private val controller: DiagnosticController
) {
    fun beginWorkflow(
        workflowName: String,
        agentId: String,
        parentWorkflowId: String? = null,
        metadata: Map<String, String> = emptyMap()
    ): AgentWorkflowContext {
        val opCtx = controller.beginOperation(
            module = DiagnosticSubsystem.AGENT_MANAGER,
            operationName = workflowName,
            metadata = buildMap {
                put("agent_id", agentId)
                put("workflow_name", workflowName)
                if (!parentWorkflowId.isNullOrBlank()) {
                    put("parent_workflow_id", parentWorkflowId)
                }
                putAll(metadata)
            }
        )
        val wfCtx = AgentWorkflowContext(
            workflowId = opCtx.operationId,
            agentId = agentId,
            workflowName = workflowName,
            parentWorkflowId = parentWorkflowId,
            operationContext = opCtx
        )
        controller.record(
            module = DiagnosticSubsystem.AGENT_MANAGER,
            eventType = "agent_workflow_started",
            severity = DiagnosticSeverity.INFO,
            result = DiagnosticResult.PASS,
            operationContext = opCtx,
            diagnosticDetails = mapOf(
                "workflow_id" to wfCtx.workflowId,
                "agent_id" to agentId,
                "workflow_name" to workflowName
            )
        )
        return wfCtx
    }

    fun recordAgentInit(
        ctx: AgentWorkflowContext,
        agentRole: String,
        details: Map<String, String> = emptyMap()
    ): DiagnosticEvent = controller.record(
        module = DiagnosticSubsystem.AGENT_MANAGER,
        eventType = "agent_initialized",
        severity = DiagnosticSeverity.INFO,
        result = DiagnosticResult.PASS,
        operationContext = ctx.operationContext,
        diagnosticDetails = buildMap {
            put("workflow_id", ctx.workflowId)
            put("agent_id", ctx.agentId)
            put("agent_role", agentRole)
            putAll(details)
        }
    )

    fun recordTaskAssigned(
        ctx: AgentWorkflowContext,
        taskName: String,
        assigneeAgentId: String,
        details: Map<String, String> = emptyMap()
    ): DiagnosticEvent = controller.record(
        module = DiagnosticSubsystem.AGENT_MANAGER,
        eventType = "agent_task_assigned",
        severity = DiagnosticSeverity.INFO,
        result = DiagnosticResult.PASS,
        operationContext = ctx.operationContext,
        diagnosticDetails = buildMap {
            put("workflow_id", ctx.workflowId)
            put("task_name", taskName)
            put("assignee_agent_id", assigneeAgentId)
            putAll(details)
        }
    )

    fun recordSequentialTransition(
        ctx: AgentWorkflowContext,
        fromStage: String,
        toStage: String,
        details: Map<String, String> = emptyMap()
    ): DiagnosticEvent = controller.record(
        module = DiagnosticSubsystem.AGENT_MANAGER,
        eventType = "agent_sequential_transition",
        severity = DiagnosticSeverity.INFO,
        result = DiagnosticResult.PASS,
        operationContext = ctx.operationContext,
        diagnosticDetails = buildMap {
            put("workflow_id", ctx.workflowId)
            put("from_stage", fromStage)
            put("to_stage", toStage)
            putAll(details)
        }
    )

    fun recordContextHandoff(
        ctx: AgentWorkflowContext,
        fromAgentId: String,
        toAgentId: String,
        tokenBudget: Int? = null,
        details: Map<String, String> = emptyMap()
    ): DiagnosticEvent = controller.record(
        module = DiagnosticSubsystem.AGENT_MANAGER,
        eventType = "agent_context_handoff",
        severity = DiagnosticSeverity.INFO,
        result = DiagnosticResult.PASS,
        operationContext = ctx.operationContext,
        diagnosticDetails = buildMap {
            put("workflow_id", ctx.workflowId)
            put("from_agent_id", fromAgentId)
            put("to_agent_id", toAgentId)
            if (tokenBudget != null) put("token_budget", tokenBudget.toString())
            putAll(details)
        }
    )

    fun recordToolExecution(
        ctx: AgentWorkflowContext,
        toolName: String,
        success: Boolean,
        durationMs: Long,
        errorCode: DiagnosticErrorCode = DiagnosticErrorCode.NONE,
        details: Map<String, String> = emptyMap()
    ): DiagnosticEvent = controller.record(
        module = DiagnosticSubsystem.AGENT_MANAGER,
        eventType = "agent_tool_executed",
        severity = if (success) DiagnosticSeverity.INFO else DiagnosticSeverity.ERROR,
        result = if (success) DiagnosticResult.PASS else DiagnosticResult.FAIL,
        errorCode = if (success) DiagnosticErrorCode.NONE else errorCode,
        operationContext = ctx.operationContext,
        durationMs = durationMs.coerceAtLeast(0L),
        diagnosticDetails = buildMap {
            put("workflow_id", ctx.workflowId)
            put("tool_name", toolName)
            putAll(details)
        }
    )

    fun recordSearchOperation(
        ctx: AgentWorkflowContext,
        searchScope: String,
        resultCount: Int,
        durationMs: Long,
        success: Boolean = true,
        errorCode: DiagnosticErrorCode = DiagnosticErrorCode.NONE,
        details: Map<String, String> = emptyMap()
    ): DiagnosticEvent = controller.record(
        module = DiagnosticSubsystem.AGENT_MANAGER,
        eventType = "agent_search_operation",
        severity = if (success) DiagnosticSeverity.INFO else DiagnosticSeverity.WARNING,
        result = if (success) DiagnosticResult.PASS else DiagnosticResult.FAIL,
        errorCode = if (success) DiagnosticErrorCode.NONE else errorCode,
        operationContext = ctx.operationContext,
        durationMs = durationMs.coerceAtLeast(0L),
        diagnosticDetails = buildMap {
            put("workflow_id", ctx.workflowId)
            put("search_scope", searchScope)
            put("result_count", resultCount.toString())
            putAll(details)
        }
    )

    fun recordTimeout(
        ctx: AgentWorkflowContext,
        stepName: String,
        timeoutMs: Long,
        details: Map<String, String> = emptyMap()
    ): DiagnosticEvent = controller.record(
        module = DiagnosticSubsystem.AGENT_MANAGER,
        eventType = "agent_step_timeout",
        severity = DiagnosticSeverity.ERROR,
        result = DiagnosticResult.FAIL,
        errorCode = DiagnosticErrorCode.OPERATION_CANCELLED,
        operationContext = ctx.operationContext,
        durationMs = timeoutMs.coerceAtLeast(0L),
        diagnosticDetails = buildMap {
            put("workflow_id", ctx.workflowId)
            put("step_name", stepName)
            put("timeout_ms", timeoutMs.toString())
            putAll(details)
        }
    )

    fun recordCancellation(
        ctx: AgentWorkflowContext,
        reason: String,
        details: Map<String, String> = emptyMap()
    ): DiagnosticEvent = controller.record(
        module = DiagnosticSubsystem.AGENT_MANAGER,
        eventType = "agent_workflow_cancelled",
        severity = DiagnosticSeverity.WARNING,
        result = DiagnosticResult.FAIL,
        errorCode = DiagnosticErrorCode.OPERATION_CANCELLED,
        operationContext = ctx.operationContext,
        diagnosticDetails = buildMap {
            put("workflow_id", ctx.workflowId)
            put("reason", reason)
            putAll(details)
        }
    )

    fun recordRetry(
        ctx: AgentWorkflowContext,
        stepName: String,
        attempt: Int,
        maxAttempts: Int,
        reason: String,
        details: Map<String, String> = emptyMap()
    ): DiagnosticEvent = controller.record(
        module = DiagnosticSubsystem.AGENT_MANAGER,
        eventType = "agent_step_retried",
        severity = DiagnosticSeverity.WARNING,
        result = DiagnosticResult.WARNING,
        operationContext = ctx.operationContext,
        diagnosticDetails = buildMap {
            put("workflow_id", ctx.workflowId)
            put("step_name", stepName)
            put("attempt", attempt.toString())
            put("max_attempts", maxAttempts.toString())
            put("reason", reason)
            putAll(details)
        }
    )

    fun recordWorkflowCompleted(
        ctx: AgentWorkflowContext,
        details: Map<String, String> = emptyMap()
    ): DiagnosticEvent = controller.record(
        module = DiagnosticSubsystem.AGENT_MANAGER,
        eventType = "agent_workflow_completed",
        severity = DiagnosticSeverity.INFO,
        result = DiagnosticResult.PASS,
        operationContext = ctx.operationContext,
        diagnosticDetails = buildMap {
            put("workflow_id", ctx.workflowId)
            put("agent_id", ctx.agentId)
            putAll(details)
        }
    )

    fun recordWorkflowFailed(
        ctx: AgentWorkflowContext,
        errorCode: DiagnosticErrorCode,
        reason: String,
        details: Map<String, String> = emptyMap()
    ): DiagnosticEvent = controller.record(
        module = DiagnosticSubsystem.AGENT_MANAGER,
        eventType = "agent_workflow_failed",
        severity = DiagnosticSeverity.ERROR,
        result = DiagnosticResult.FAIL,
        errorCode = errorCode,
        operationContext = ctx.operationContext,
        diagnosticDetails = buildMap {
            put("workflow_id", ctx.workflowId)
            put("reason", reason)
            putAll(details)
        }
    )
}
