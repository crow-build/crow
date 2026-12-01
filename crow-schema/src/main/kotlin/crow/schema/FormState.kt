package crow.schema

import crow.signals.Disposable
import crow.signals.Read
import crow.signals.Signal
import crow.signals.derived
import crow.signals.signal

/** Controls when [FieldState.error] becomes visible in the UI. */
public enum class ValidationMode {
    /** Validates and displays errors immediately on every keystroke or value change. */
    OnChange,

    /**
     * Displays errors only after the field loses focus ([FieldState.onBlur]) or the form submits.
     */
    OnBlur,

    /** Displays errors only after [FormState.submit] or [FormState.validateAll] is invoked. */
    OnSubmit,

    /**
     * Stays quiet while the user types for the first time, then validates live on every edit once
     * the field has been blurred or the form has been submitted (best UX default).
     */
    OnTouched,
}

/**
 * Asynchronous field validator (for example, checking username availability against a server).
 *
 * Invoke `onResult` with an error message string on failure, or `null` when valid. May return a
 * [Disposable] that [FieldState] disposes automatically if a newer value supersedes this check.
 */
public fun interface AsyncFieldValidator<T> {
    public fun validate(value: T, onResult: (error: String?) -> Unit): Disposable?
}

/**
 * Fine-grained reactive state for a single form field owned by a [FormState].
 *
 * Every property ([value], [error], [issues], [touched], [dirty], [valid], [validating]) is a
 * `crow-signals` reactive primitive: editing one field updates only its own listeners without
 * re-evaluating unrelated fields.
 */
public class FieldState<T>
internal constructor(
    public val name: String,
    private val initialValue: T,
    private val schema: Schema<T>,
    private val mode: ValidationMode,
    private val submitCount: Read<Int>,
    private val crossFieldError: Read<String?>,
    private val asyncValidator: AsyncFieldValidator<T>?,
) {
    /**
     * Live two-way editable value signal (bind directly into `TextField`, `Switch`, `Slider`,
     * etc.).
     */
    public val value: Signal<T> = signal(initialValue)

    private val touchedSignal = signal(false)
    private val blurredSignal = signal(false)
    private val externalErrorSignal = signal<String?>(null)
    private val asyncErrorSignal = signal<String?>(null)
    private val validatingSignal = signal(false)

    private var asyncGeneration = 0
    private var activeAsyncHandle: Disposable? = null
    private var asyncValidated = false
    private var lastAsyncValue: Any? = null

    /** `true` once the user has blurred this field or the form was submitted. Tracked. */
    public val touched: Read<Boolean>
        get() = touchedSignal

    /** `true` when [value] differs from its initial value. Tracked. */
    public val dirty: Read<Boolean> = derived { value.value != initialValue }

    /** `true` while an [AsyncFieldValidator] check is currently in flight. Tracked. */
    public val validating: Read<Boolean>
        get() = validatingSignal

    /** All current synchronous, cross-field, async, and external validation issues. Tracked. */
    public val issues: Read<List<ValidationIssue>> = derived {
        val syncIssues = schema.safeParse(value.value).issuesOrEmpty.map { it.prependPath(name) }
        val cross = crossFieldError.value
        val asyncErr = asyncErrorSignal.value
        val external = externalErrorSignal.value
        if (cross == null && asyncErr == null && external == null) {
            syncIssues
        } else {
            val out = ArrayList<ValidationIssue>(syncIssues.size + 3)
            out.addAll(syncIssues)
            if (cross != null)
                out += ValidationIssue(path = listOf(name), code = "cross_field", message = cross)
            if (asyncErr != null)
                out += ValidationIssue(path = listOf(name), code = "async", message = asyncErr)
            if (external != null)
                out += ValidationIssue(path = listOf(name), code = "external", message = external)
            out
        }
    }

    /**
     * `true` when this field currently has zero issues and no in-flight async validation. Tracked.
     */
    public val valid: Read<Boolean> = derived {
        issues.value.isEmpty() && !validatingSignal.value
    }

    /**
     * First error message that should be displayed to the user under the active [ValidationMode],
     * or `null` when valid or suppressed until interaction. Tracked.
     */
    public val error: Read<String?> = derived {
        val all = issues.value
        if (all.isEmpty()) return@derived null
        // Explicit server/external errors always surface immediately.
        if (externalErrorSignal.value != null) return@derived all.first().message
        val show =
            when (mode) {
                ValidationMode.OnChange -> true
                ValidationMode.OnBlur -> blurredSignal.value || submitCount.value > 0
                ValidationMode.OnSubmit -> submitCount.value > 0
                ValidationMode.OnTouched -> touchedSignal.value || submitCount.value > 0
            }
        if (show) all.first().message else null
    }

    /**
     * Updates [value], clears any stale external error, and triggers async validation (cancelling
     * any superseded in-flight check) when synchronous validation passes.
     */
    public fun setValue(next: T) {
        externalErrorSignal.value = null
        value.value = next
        if (asyncValidator != null) triggerAsyncCheck(next)
    }

    /**
     * Marks this field as blurred/touched and kicks off async validation if configured and not yet
     * checked.
     */
    public fun onBlur() {
        blurredSignal.value = true
        touchedSignal.value = true
        val current = value.peek()
        if (asyncValidator != null && needsAsyncCheck(current)) {
            triggerAsyncCheck(current)
        }
    }

    /** Marks this field as touched so [error] displays according to [ValidationMode.OnTouched]. */
    public fun touch() {
        touchedSignal.value = true
    }

    /** Attaches or clears an external (for example, server-returned) error on this field. */
    public fun setExternalError(message: String?) {
        externalErrorSignal.value = message
    }

    /**
     * Marks this field touched, triggers async validation if needed, and returns whether it is
     * currently valid.
     */
    public fun validate(): Boolean {
        touchedSignal.value = true
        blurredSignal.value = true
        val current = value.peek()
        if (
            asyncValidator != null &&
                schema.safeParse(current).isSuccess &&
                needsAsyncCheck(current)
        ) {
            triggerAsyncCheck(current)
        }
        return issues.value.isEmpty() && !validatingSignal.peek()
    }

    /** Resets value, touched, dirty, async, and external error state back to [initialValue]. */
    public fun reset() {
        cancelAsync()
        asyncValidated = false
        lastAsyncValue = null
        value.value = initialValue
        touchedSignal.value = false
        blurredSignal.value = false
        externalErrorSignal.value = null
        asyncErrorSignal.value = null
    }

    internal fun cancelAsync() {
        asyncGeneration++
        activeAsyncHandle?.dispose()
        activeAsyncHandle = null
        validatingSignal.value = false
    }

    private fun needsAsyncCheck(candidate: T): Boolean =
        !validatingSignal.peek() && (!asyncValidated || lastAsyncValue != candidate)

    private fun triggerAsyncCheck(candidate: T) {
        cancelAsync()
        asyncValidated = false
        lastAsyncValue = null
        if (!schema.safeParse(candidate).isSuccess) {
            asyncErrorSignal.value = null
            return
        }
        val validator = asyncValidator ?: return
        val gen = ++asyncGeneration
        validatingSignal.value = true
        asyncErrorSignal.value = null
        val handle =
            validator.validate(candidate) { err ->
                if (gen != asyncGeneration) return@validate
                activeAsyncHandle = null
                validatingSignal.value = false
                asyncValidated = true
                lastAsyncValue = candidate
                asyncErrorSignal.value = err
            }
        if (gen == asyncGeneration && validatingSignal.peek()) {
            activeAsyncHandle = handle
        } else {
            handle?.dispose()
        }
    }
}

private class CrossFieldRule(
    val targetField: String,
    val message: String,
    val predicate: () -> Boolean,
)

/**
 * Signal-backed reactive form controller coordinating typed [FieldState]s, cross-field rules, async
 * race-safe validation, and submission state.
 *
 * ```kotlin
 * val form = FormState()
 * val email = form.field("email", "", Schemas.string().trim().email())
 * val password = form.field("password", "", Schemas.string().min(8))
 * val confirm = form.field("confirm", "", Schemas.string().nonBlank())
 * form.crossField("confirm", "Passwords must match") { password.value.value == confirm.value.value }
 * ```
 */
public class FormState(public val mode: ValidationMode = ValidationMode.OnTouched) : Disposable {
    private val fieldsSignal = signal<List<FieldState<*>>>(emptyList())
    private val crossRulesSignal = signal<List<CrossFieldRule>>(emptyList())
    private val submitCountSignal = signal(0)
    private val submittingSignal = signal(false)

    /** Number of times [submit] has been invoked since mount or last [reset]. Tracked. */
    public val submitCount: Read<Int>
        get() = submitCountSignal

    /** `true` while an asynchronous submission is marked in flight via [setSubmitting]. Tracked. */
    public val isSubmitting: Read<Boolean>
        get() = submittingSignal

    /** `true` when every registered field is valid and no async check is running. Tracked. */
    public val isValid: Read<Boolean> = derived {
        fieldsSignal.value.all { it.valid.value }
    }

    /** `true` when at least one registered field differs from its initial value. Tracked. */
    public val isDirty: Read<Boolean> = derived {
        fieldsSignal.value.any { it.dirty.value }
    }

    /** `true` while any registered field has an in-flight async validation check. Tracked. */
    public val isValidating: Read<Boolean> = derived {
        fieldsSignal.value.any { it.validating.value }
    }

    /** Aggregated list of all current issues across all registered fields. Tracked. */
    public val allIssues: Read<List<ValidationIssue>> = derived {
        val out = ArrayList<ValidationIssue>()
        for (f in fieldsSignal.value) out.addAll(f.issues.value)
        out
    }

    /**
     * Registers and returns a fine-grained [FieldState] validated by [schema] and optional
     * [asyncValidator].
     */
    public fun <T> field(
        name: String,
        initial: T,
        schema: Schema<T>,
        mode: ValidationMode = this.mode,
        asyncValidator: AsyncFieldValidator<T>? = null,
    ): FieldState<T> {
        val crossError = derived {
            crossRulesSignal.value
                .firstOrNull { it.targetField == name && !it.predicate() }
                ?.message
        }
        val state =
            FieldState(
                name = name,
                initialValue = initial,
                schema = schema,
                mode = mode,
                submitCount = submitCountSignal,
                crossFieldError = crossError,
                asyncValidator = asyncValidator,
            )
        fieldsSignal.value = fieldsSignal.peek() + state
        return state
    }

    /**
     * Registers a reactive cross-field rule whose error [message] attaches automatically to
     * [targetField] whenever [predicate] evaluates to `false`.
     */
    public fun crossField(
        targetField: String,
        message: String,
        predicate: () -> Boolean,
    ) {
        crossRulesSignal.value =
            crossRulesSignal.peek() + CrossFieldRule(targetField, message, predicate)
    }

    /** Marks every field touched and returns `true` iff every field and cross-field rule passes. */
    public fun validateAll(): Boolean {
        var allOk = true
        for (f in fieldsSignal.peek()) {
            if (!f.validate()) allOk = false
        }
        return allOk && isValid.value
    }

    /**
     * Increments [submitCount], validates every field, and invokes [onValid] only if the entire
     * form is valid and not already validating or submitting. Returns `true` if [onValid] ran.
     */
    public fun submit(onValid: () -> Unit): Boolean {
        if (submittingSignal.peek()) return false
        submitCountSignal.value = submitCountSignal.peek() + 1
        if (!validateAll()) return false
        onValid()
        return true
    }

    /** Updates [isSubmitting] for async form submit handlers. */
    public fun setSubmitting(submitting: Boolean) {
        submittingSignal.value = submitting
    }

    /** Resets every field to its initial value and clears submission/touched/error state. */
    public fun reset() {
        submitCountSignal.value = 0
        submittingSignal.value = false
        for (f in fieldsSignal.peek()) f.reset()
    }

    /** Cancels any in-flight async field validators. */
    override fun dispose() {
        for (f in fieldsSignal.peek()) f.cancelAsync()
    }
}
