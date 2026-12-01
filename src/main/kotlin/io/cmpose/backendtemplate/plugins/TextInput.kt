package io.cmpose.backendtemplate.plugins

/**
 * Whether this text holds a control character (Unicode category Cc: U+0000–U+001F and U+007F–U+009F). With
 * [allowLineBreaks], tab, line feed and carriage return are allowed, as a multi-line field needs them. Text a client
 * sends is checked with it before it is stored: PostgreSQL refuses U+0000 in `text`, and the others have no place in
 * a name or title.
 */
fun String.hasControlCharacters(allowLineBreaks: Boolean = false): Boolean = any { c ->
    Character.isISOControl(c) && !(allowLineBreaks && (c == '\t' || c == '\n' || c == '\r'))
}
