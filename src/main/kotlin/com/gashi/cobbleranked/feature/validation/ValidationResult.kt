package com.gashi.cobbleranked.feature.validation

import com.cobblemon.mod.common.pokemon.Pokemon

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

data class ValidationError(
    val pokemon: Pokemon?,
    val type: ValidationErrorType,
    val reason: String
)

enum class ValidationErrorType {
    INSUFFICIENT_POKEMON,
    BLACKLISTED_SPECIES,
    BLACKLISTED_LABEL,
    BLACKLISTED_MOVE,
    ILLEGAL_MOVE,
    BLACKLISTED_ABILITY,
    BLACKLISTED_ITEM,
    LABEL_LIMIT_EXCEEDED,
    DUPLICATE_SPECIES,
    DUPLICATE_ITEM,
    FORMAT_VIOLATION
}
