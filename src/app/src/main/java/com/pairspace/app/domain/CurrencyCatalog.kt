// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import java.util.Locale

/**
 * Full ISO 4217 currency catalogue used by the shared-expenses feature.
 *
 * Money is always a `Long` in the currency's minor unit, so the two facts this catalogue
 * must get right are the number of decimal digits (JPY has none, BHD has three, CLF has
 * four) and the display symbol. The list is data-only and Android-free, which keeps it
 * JVM-testable and lets the picker stay a plain framework dialog.
 *
 * Entries: `code|symbol|minorDigits|name`. An empty symbol means "show the code".
 */
object CurrencyCatalog {

    /** Currencies offered as one-tap chips in the expense form, most-used first. */
    val COMMON: List<String> = listOf(
        "USD", "EUR", "GBP", "CNY", "JPY", "KRW",
        "INR", "CAD", "AUD", "CHF", "BRL", "MXN",
    )

    private val TABLE = """
AED|د.إ|2|UAE dirham
AFN|؋|2|Afghan afghani
ALL|L|2|Albanian lek
AMD|֏|2|Armenian dram
ANG|ƒ|2|Netherlands Antillean guilder
AOA|Kz|2|Angolan kwanza
ARS|$|2|Argentine peso
AUD|$|2|Australian dollar
AWG|ƒ|2|Aruban florin
AZN|₼|2|Azerbaijani manat
BAM|KM|2|Bosnia-Herzegovina convertible mark
BBD|$|2|Barbadian dollar
BDT|৳|2|Bangladeshi taka
BGN|лв|2|Bulgarian lev
BHD|.د.ب|3|Bahraini dinar
BIF|FBu|0|Burundian franc
BMD|$|2|Bermudian dollar
BND|$|2|Brunei dollar
BOB|Bs.|2|Bolivian boliviano
BOV|Bs.|2|Bolivian Mvdol
BRL|R${'$'}|2|Brazilian real
BSD|$|2|Bahamian dollar
BTN|Nu.|2|Bhutanese ngultrum
BWP|P|2|Botswana pula
BYN|Br|2|Belarusian ruble
BZD|BZ${'$'}|2|Belize dollar
CAD|$|2|Canadian dollar
CDF|FC|2|Congolese franc
CHE|CHF|2|WIR euro
CHF|CHF|2|Swiss franc
CHW|CHF|2|WIR franc
CLF|CLF|4|Unidad de Fomento
CLP|$|0|Chilean peso
CNY|¥|2|Chinese yuan
COP|$|2|Colombian peso
COU|COU|2|Unidad de Valor Real
CRC|₡|2|Costa Rican colon
CUP|$|2|Cuban peso
CVE|$|2|Cape Verdean escudo
CZK|Kč|2|Czech koruna
DJF|Fdj|0|Djiboutian franc
DKK|kr|2|Danish krone
DOP|RD${'$'}|2|Dominican peso
DZD|د.ج|2|Algerian dinar
EGP|E£|2|Egyptian pound
ERN|Nfk|2|Eritrean nakfa
ETB|Br|2|Ethiopian birr
EUR|€|2|Euro
FJD|$|2|Fijian dollar
FKP|£|2|Falkland Islands pound
GBP|£|2|British pound
GEL|₾|2|Georgian lari
GHS|₵|2|Ghanaian cedi
GIP|£|2|Gibraltar pound
GMD|D|2|Gambian dalasi
GNF|FG|0|Guinean franc
GTQ|Q|2|Guatemalan quetzal
GYD|$|2|Guyanese dollar
HKD|$|2|Hong Kong dollar
HNL|L|2|Honduran lempira
HTG|G|2|Haitian gourde
HUF|Ft|2|Hungarian forint
IDR|Rp|2|Indonesian rupiah
ILS|₪|2|Israeli new shekel
INR|₹|2|Indian rupee
IQD|ع.د|3|Iraqi dinar
IRR|﷼|2|Iranian rial
ISK|kr|0|Icelandic krona
JMD|$|2|Jamaican dollar
JOD|د.ا|3|Jordanian dinar
JPY|¥|0|Japanese yen
KES|KSh|2|Kenyan shilling
KGS|с|2|Kyrgyzstani som
KHR|៛|2|Cambodian riel
KMF|CF|0|Comorian franc
KPW|₩|2|North Korean won
KRW|₩|0|South Korean won
KWD|د.ك|3|Kuwaiti dinar
KYD|$|2|Cayman Islands dollar
KZT|₸|2|Kazakhstani tenge
LAK|₭|2|Lao kip
LBP|ل.ل|2|Lebanese pound
LKR|Rs|2|Sri Lankan rupee
LRD|$|2|Liberian dollar
LSL|L|2|Lesotho loti
LYD|ل.د|3|Libyan dinar
MAD|د.م.|2|Moroccan dirham
MDL|L|2|Moldovan leu
MGA|Ar|2|Malagasy ariary
MKD|ден|2|Macedonian denar
MMK|K|2|Myanmar kyat
MNT|₮|2|Mongolian tugrik
MOP|MOP${'$'}|2|Macanese pataca
MRU|UM|2|Mauritanian ouguiya
MUR|₨|2|Mauritian rupee
MVR|Rf|2|Maldivian rufiyaa
MWK|MK|2|Malawian kwacha
MXN|$|2|Mexican peso
MXV|MXV|2|Mexican Unidad de Inversion
MYR|RM|2|Malaysian ringgit
MZN|MT|2|Mozambican metical
NAD|$|2|Namibian dollar
NGN|₦|2|Nigerian naira
NIO|C${'$'}|2|Nicaraguan cordoba
NOK|kr|2|Norwegian krone
NPR|₨|2|Nepalese rupee
NZD|$|2|New Zealand dollar
OMR|ر.ع.|3|Omani rial
PAB|B/.|2|Panamanian balboa
PEN|S/|2|Peruvian sol
PGK|K|2|Papua New Guinean kina
PHP|₱|2|Philippine peso
PKR|₨|2|Pakistani rupee
PLN|zł|2|Polish zloty
PYG|₲|0|Paraguayan guarani
QAR|ر.ق|2|Qatari riyal
RON|lei|2|Romanian leu
RSD|дин|2|Serbian dinar
RUB|₽|2|Russian ruble
RWF|FRw|0|Rwandan franc
SAR|ر.س|2|Saudi riyal
SBD|$|2|Solomon Islands dollar
SCR|₨|2|Seychellois rupee
SDG|ج.س.|2|Sudanese pound
SEK|kr|2|Swedish krona
SGD|$|2|Singapore dollar
SHP|£|2|Saint Helena pound
SLE|Le|2|Sierra Leonean leone
SOS|Sh|2|Somali shilling
SRD|$|2|Surinamese dollar
SSP|£|2|South Sudanese pound
STN|Db|2|Sao Tome and Principe dobra
SVC|₡|2|Salvadoran colon
SYP|£|2|Syrian pound
SZL|E|2|Eswatini lilangeni
THB|฿|2|Thai baht
TJS|ЅМ|2|Tajikistani somoni
TMT|m|2|Turkmenistani manat
TND|د.ت|3|Tunisian dinar
TOP|T${'$'}|2|Tongan paanga
TRY|₺|2|Turkish lira
TTD|$|2|Trinidad and Tobago dollar
TWD|NT${'$'}|2|New Taiwan dollar
TZS|TSh|2|Tanzanian shilling
UAH|₴|2|Ukrainian hryvnia
UGX|USh|0|Ugandan shilling
USD|$|2|United States dollar
USN|${'$'}N|2|United States dollar (next day)
UYI|UYI|0|Uruguay Peso en Unidades Indexadas
UYU|${'$'}U|2|Uruguayan peso
UYW|UYW|4|Unidad Previsional
UZS|so'm|2|Uzbekistani som
VED|Bs.|2|Venezuelan digital bolivar
VES|Bs.|2|Venezuelan bolivar
VND|₫|0|Vietnamese dong
VUV|VT|0|Vanuatu vatu
WST|WS${'$'}|2|Samoan tala
XAF|FCFA|0|Central African CFA franc
XAG|XAG|0|Silver
XAU|XAU|0|Gold
XBA|XBA|0|European Composite Unit
XBB|XBB|0|European Monetary Unit
XBC|XBC|0|European Unit of Account 9
XBD|XBD|0|European Unit of Account 17
XCD|${'$'}|2|East Caribbean dollar
XDR|XDR|0|Special drawing rights
XOF|CFA|0|West African CFA franc
XPD|XPD|0|Palladium
XPF|₣|0|CFP franc
XPT|XPT|0|Platinum
XSU|XSU|0|Sucre
XTS|XTS|0|Testing currency
XUA|XUA|0|ADB Unit of Account
XXX|XXX|0|No currency
YER|﷼|2|Yemeni rial
ZAR|R|2|South African rand
ZMW|ZK|2|Zambian kwacha
ZWG|ZiG|2|Zimbabwe Gold
""".trimIndent()

    /** One row of the catalogue. */
    data class Currency(
        val code: String,
        val symbol: String,
        val minorDigits: Int,
        val name: String,
    ) {
        /** "USD — United States dollar" for pickers. */
        val label: String get() = if (symbol.isBlank()) "$code — $name" else "$code $symbol — $name"
    }

    private val rows: List<Currency> by lazy {
        TABLE.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .mapNotNull { line ->
                val parts = line.split('|')
                if (parts.size < 4) return@mapNotNull null
                val code = parts[0].trim().uppercase(Locale.ROOT)
                if (code.length != 3) return@mapNotNull null
                val digits = parts[2].trim().toIntOrNull() ?: 2
                Currency(code, parts[1].trim(), digits.coerceIn(0, 4), parts[3].trim())
            }
            .distinctBy { it.code }
            .sortedBy { it.code }
            .toList()
    }

    private val byCode: Map<String, Currency> by lazy { rows.associateBy { it.code } }

    /** All active ISO codes, alphabetical. */
    fun codes(): List<String> = rows.map { it.code }

    /** All rows, alphabetical by code. */
    fun all(): List<Currency> = rows

    /** The row for [currency], or null when the code is unknown. */
    fun of(currency: String): Currency? = byCode[normalize(currency)]

    /** True when [currency] is a known ISO 4217 code. */
    fun contains(currency: String): Boolean = byCode.containsKey(normalize(currency))

    /**
     * Number of decimal digits in [currency]'s minor unit. Unknown codes default to two,
     * which keeps legacy rows readable instead of rejecting them.
     */
    fun minorDigits(currency: String): Int = of(currency)?.minorDigits ?: 2

    /**
     * Display prefix for [currency]: "$" for USD, "¥" for JPY, and "XYZ " for an unknown
     * code so the amount is still unambiguous.
     */
    fun symbol(currency: String): String {
        val row = of(currency)
        return row?.symbol?.takeIf { it.isNotBlank() } ?: (normalize(currency) + " ")
    }

    /** Human name for [currency], or the code itself when unknown. */
    fun name(currency: String): String = of(currency)?.name ?: normalize(currency)

    /** Case/space-insensitive code form used everywhere money is stored or compared. */
    fun normalize(currency: String): String = currency.trim().uppercase(Locale.ROOT)

    /** Catalogue rows whose code or name contains [query] (empty query returns all). */
    fun search(query: String): List<Currency> {
        val needle = query.trim().uppercase(Locale.ROOT)
        if (needle.isEmpty()) return rows
        return rows.filter {
            it.code.contains(needle) || it.name.uppercase(Locale.ROOT).contains(needle)
        }
    }

    /** Common chips first, then the rest of the alphabet, for a compact picker row. */
    fun commonFirst(): List<Currency> {
        val common = COMMON.mapNotNull { byCode[it] }
        val rest = rows.filter { it.code !in COMMON }
        return common + rest
    }
}

