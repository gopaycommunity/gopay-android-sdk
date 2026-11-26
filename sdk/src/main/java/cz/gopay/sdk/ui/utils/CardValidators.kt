package cz.gopay.sdk.ui.utils

/**
 * Whether [this] is one of the digits a card field takes: the ASCII ones, `0` to `9`.
 * `Char.isDigit()` also takes the digits of other scripts, which a keyboard or a paste can
 * deliver, and `toIntOrNull` reads them as numbers; no card number, expiration or CVV has them,
 * and the iOS form refuses them in every field too.
 */
internal fun Char.isCardDigit(): Boolean = this in '0'..'9'

/**
 * Simple input validator for card numbers that only allows digits: the ASCII ones, `0` to `9`.
 * `Char.isDigit()` also takes the digits of other scripts, which a keyboard or a paste can
 * deliver; a card number has none, and the iOS form refuses them too.
 */
internal object CardNumberInputValidator {
    fun validateInput(input: String, maxLength: Int = 16): String {
        return getDigitsOnly(input).take(maxLength)
    }
    fun isComplete(input: String): Boolean {
        return getDigitsOnly(input).length == 16
    }
    fun getDigitsOnly(input: String): String {
        return input.filter { it.isCardDigit() }
    }
    fun isValidLength(input: String): Boolean {
        val digits = getDigitsOnly(input)
        return digits.length == 16
    }
    fun isValidLuhn(cardNumber: String): Boolean {
        val digits = getDigitsOnly(cardNumber)
        if (digits.length != 16) return false
        var sum = 0
        var alternate = false
        for (i in digits.length - 1 downTo 0) {
            var digit = digits[i].digitToInt()
            if (alternate) {
                digit *= 2
                if (digit > 9) {
                    digit = (digit % 10) + 1
                }
            }
            sum += digit
            alternate = !alternate
        }
        return sum % 10 == 0
    }
}

internal object ExpirationDateInputValidator {
    fun validateInput(input: String): String {
        return input.filter { it.isCardDigit() }.take(4)
    }
    fun isComplete(input: String): Boolean {
        return input.filter { it.isCardDigit() }.length == 4
    }
    fun isValidLength(expirationDate: String): Boolean {
        return CardValidator.isValidLength(expirationDate)
    }
    fun isValidDate(expirationDate: String): Boolean {
        return CardValidator.isValidDate(expirationDate)
    }
}

internal object CvvValidator {
    private const val MIN_CVV_LENGTH = 3
    private const val MAX_CVV_LENGTH = 3
    /**
     * The CVV the field keeps of what arrives in it: its digits `0` to `9`, at most three, as the
     * expiration and the iOS form keep theirs. Anything else is dropped character by character,
     * so a paste with a space or a foreign digit keeps the digits it has.
     */
    @Suppress("UNUSED_PARAMETER")
    fun validateInput(input: String, currentCvv: String): String =
        input.filter { it.isCardDigit() }.take(MAX_CVV_LENGTH)
    fun isValidLength(cvv: String): Boolean {
        return cvv.length in MIN_CVV_LENGTH..MAX_CVV_LENGTH
    }
    fun isComplete(cvv: String): Boolean {
        return cvv.length >= MIN_CVV_LENGTH
    }
    fun isNumeric(cvv: String): Boolean {
        return cvv.all { it.isCardDigit() }
    }
}

internal object CardValidator {
    data class ValidationResult(
        val isValid: Boolean,
        val errorMessage: String? = null
    ) {
        companion object {
            fun valid() = ValidationResult(true)
            fun invalid(message: String) = ValidationResult(false, message)
        }
    }
    data class CardValidationResult(
        val cardNumber: ValidationResult,
        val expirationDate: ValidationResult,
        val cvv: ValidationResult,
        val isAllValid: Boolean = cardNumber.isValid && expirationDate.isValid && cvv.isValid
    )
    fun validateCardNumber(cardNumber: String, requireLuhn: Boolean = true): ValidationResult {
        val digitsOnly = CardNumberInputValidator.getDigitsOnly(cardNumber)
        return when {
            digitsOnly.isEmpty() -> ValidationResult.invalid("Card number is required")
            !CardNumberInputValidator.isValidLength(digitsOnly) -> ValidationResult.invalid("Card number must be 16 digits")
            requireLuhn && !CardNumberInputValidator.isValidLuhn(digitsOnly) -> ValidationResult.invalid(
                "Invalid card number"
            )
            // A brand the form does not accept reads like a number that fails the Luhn check.
            CardBrand.of(digitsOnly) == null -> ValidationResult.invalid("Invalid card number")
            else -> ValidationResult.valid()
        }
    }

    /**
     * Whether [cardNumber] is a whole card number the form accepts: 16 digits, the Luhn check and
     * a brand of [CardBrand]. The one check behind the field's validity, its error, the submit
     * and the jump of the focus to the expiration. `completesCardNumber` on iOS.
     */
    fun completesCardNumber(cardNumber: String): Boolean = validateCardNumber(cardNumber).isValid
    // --- Expiration date validation helpers ---
    fun isValidLength(expirationDate: String): Boolean {
        val digitsOnly = expirationDate.filter { it.isCardDigit() }
        return digitsOnly.length == 4 && expirationDate.all { it.isCardDigit() || it == '/' }
    }
    fun isValidDate(expirationDate: String): Boolean {
        val parts = expirationDate.split("/")
        if (parts.size != 2) return false
        val month = parts[0].toIntOrNull() ?: return false
        val year = parts[1].toIntOrNull() ?: return false
        if (month < 1 || month > 12) return false
        val fullYear = if (year < 50) 2000 + year else 1900 + year
        val calendar = java.util.Calendar.getInstance()
        val currentYear = calendar[java.util.Calendar.YEAR]
        val currentMonth = calendar[java.util.Calendar.MONTH] + 1
        val maxYear = currentYear + 10
        val isNotPast = when {
            fullYear > currentYear -> true
            fullYear == currentYear -> month >= currentMonth
            else -> false
        }
        val isNotTooFar = when {
            fullYear < maxYear -> true
            fullYear == maxYear -> month <= currentMonth
            else -> false
        }
        return isNotPast && isNotTooFar
    }
    fun parseExpirationDate(expirationDate: String): Pair<String, String>? {
        val parts = expirationDate.split("/")
        if (parts.size != 2) return null
        val month = parts[0].padStart(2, '0')
        val year = parts[1].padStart(2, '0')
        return Pair(month, year)
    }
    fun getDigitsOnly(formattedDate: String): String {
        return formattedDate.filter { it.isCardDigit() }
    }
    fun validateExpirationDate(expirationDate: String, requireFutureDate: Boolean = true): ValidationResult {
        return when {
            expirationDate.isEmpty() -> ValidationResult.invalid("Expiration date is required")
            !isValidLength(expirationDate) -> ValidationResult.invalid(
                "Expiration date must be MM/YY format"
            )
            requireFutureDate && !isValidDate(expirationDate) -> ValidationResult.invalid(
                "Card has expired or invalid date"
            )
            else -> ValidationResult.valid()
        }
    }
    fun validateCvv(cvv: String): ValidationResult {
        return when {
            cvv.isEmpty() -> ValidationResult.invalid("CVV is required")
            !CvvValidator.isNumeric(cvv) -> ValidationResult.invalid("CVV must contain only digits")
            !CvvValidator.isValidLength(cvv) -> ValidationResult.invalid("CVV must be 3-4 digits")
            else -> ValidationResult.valid()
        }
    }
    fun validateCard(
        cardNumber: String,
        expirationDate: String,
        cvv: String,
        requireLuhn: Boolean = true,
        requireFutureDate: Boolean = true
    ): CardValidationResult {
        return CardValidationResult(
            cardNumber = validateCardNumber(cardNumber, requireLuhn),
            expirationDate = validateExpirationDate(expirationDate, requireFutureDate),
            cvv = validateCvv(cvv)
        )
    }
} 