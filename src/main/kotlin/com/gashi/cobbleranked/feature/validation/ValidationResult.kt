package com.gashi.cobbleranked.feature.validation

import com.cobblemon.mod.common.pokemon.Pokemon

/**
 * Result of team validation.
 */
data class ValidationResult(
    val isValid: Boolean,
    val errors: List<ValidationError> = emptyList()
) {
    companion object {
        fun success() = ValidationResult(true)
        fun failure(error: ValidationError) = ValidationResult(false, listOf(error))
        fun failure(errors: List<ValidationError>) = ValidationResult(false, errors)
    }
}

/**
 * Detailed validation error.
 */
data class ValidationError(
    val pokemon: Pokemon?,
    val type: ValidationErrorType,
    val reason: String
)

/**
 * Types of validation errors.
 */
enum class ValidationErrorType {
    INSUFFICIENT_POKEMON,
    BLACKLISTED_SPECIES,
    BLACKLISTED_LABEL,
    BLACKLISTED_MOVE,
    BLACKLISTED_ABILITY,
    BLACKLISTED_ITEM,
    LABEL_LIMIT_EXCEEDED,
    DUPLICATE_SPECIES,
    DUPLICATE_ITEM,
    FORMAT_VIOLATION
}
