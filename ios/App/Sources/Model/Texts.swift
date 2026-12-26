import Foundation

/** A text of the app. Most are shared with the Android app; those only an iPhone needs are in their own table. */
func L(_ key: String, _ args: CVarArg...) -> String {
    var format = Bundle.main.localizedString(forKey: key, value: "\u{1}", table: "Extra")
    if format == "\u{1}" { format = Bundle.main.localizedString(forKey: key, value: key, table: nil) }
    return args.isEmpty ? format.replacingOccurrences(of: "%%", with: "%") : String(format: format, locale: Locale.current, arguments: args)
}
