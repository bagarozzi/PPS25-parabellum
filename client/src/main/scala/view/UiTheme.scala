package it.unibo.parabellum
package view

/** Shared neon sci-fi styles matching the Parabellum visual theme. */
object UiTheme:

  val Cyan = "#00e5ff"
  val Magenta = "#ff2a6d"
  val Gold = "#ffd54f"
  val Green = "#00e676"

  private def glow(rgba: String, radius: Int, spread: Double = 0.15): String =
    s"-fx-effect: dropshadow(gaussian, $rgba, $radius, $spread, 0, 0);"

  private def fieldStyle(bg: String, borderWidth: Double, radius: Int, pad: String, fontPt: Double, glowRgba: String, glowRadius: Int): String =
    s"""-fx-background-color: $bg; -fx-text-fill: #e8f8ff; -fx-prompt-text-fill: #6c8ea4;
       |-fx-border-color: $Cyan; -fx-border-width: $borderWidth; -fx-border-radius: $radius; -fx-background-radius: $radius;
       |-fx-padding: $pad; -fx-font-size: ${fontPt}pt; ${glow(glowRgba, glowRadius)}""".stripMargin

  private def buttonStyle(
      bg: String,
      fg: String,
      border: String,
      fontPt: Double,
      pad: String,
      radius: Int = 5,
      borderWidth: Double = 1.2,
      effect: String = ""
  ): String =
    s"""-fx-background-color: $bg; -fx-text-fill: $fg; -fx-font-size: ${fontPt}pt; -fx-font-weight: bold;
       |-fx-padding: $pad; -fx-border-color: $border; -fx-border-width: $borderWidth;
       |-fx-border-radius: $radius; -fx-background-radius: $radius; -fx-cursor: hand; $effect""".stripMargin

  val neonField: String = fieldStyle("rgba(10, 18, 30, 0.88)", 1.6, 6, "6 10 6 10", 13, "rgba(0, 229, 255, 0.42)", 8)
  val neonFieldCompact: String = fieldStyle("rgba(10, 18, 30, 0.90)", 1.4, 5, "4 8 4 8", 11, "rgba(0, 229, 255, 0.35)", 6)

  val neonPanel: String =
    s"-fx-background-color: rgba(8, 14, 24, 0.80); -fx-background-radius: 12; -fx-border-color: $Cyan; -fx-border-width: 1.5; -fx-border-radius: 12; ${glow("rgba(0, 229, 255, 0.30)", 12)}"

  val neonInviteCard: String =
    s"-fx-background-color: rgba(28, 10, 24, 0.88); -fx-background-radius: 8; -fx-border-color: $Magenta; -fx-border-width: 1.5; -fx-border-radius: 8; ${glow("rgba(255, 42, 109, 0.45)", 10, 0.2)}"

  val neonPrimaryButton: String =
    buttonStyle("rgba(10, 22, 36, 0.90)", "#e8f8ff", Cyan, 17, "9 32 9 32", 8, 1.8, glow("rgba(0, 229, 255, 0.45)", 10))
  val neonAccentButton: String =
    buttonStyle("rgba(34, 10, 26, 0.92)", "#ffe8f0", Magenta, 17, "9 32 9 32", 8, 1.8, glow("rgba(255, 42, 109, 0.45)", 10))
  val neonActionButton: String =
    buttonStyle("rgba(10, 22, 36, 0.90)", "#e8f8ff", Cyan, 14, "7 20 7 20", 7, 1.5, glow("rgba(0, 229, 255, 0.35)", 8))
  val neonAccentActionButton: String =
    buttonStyle("rgba(34, 10, 26, 0.90)", "#ffe8f0", Magenta, 14, "7 20 7 20", 7, 1.5, glow("rgba(255, 42, 109, 0.35)", 8))
  val neonPanelButton: String =
    buttonStyle("rgba(10, 22, 36, 0.92)", "#e8f8ff", Cyan, 11.5, "5 14 5 14", 6, 1.4)
  val neonSmallButton: String =
    buttonStyle("rgba(12, 24, 38, 0.92)", "#e8f8ff", Cyan, 10.5, "3 8 3 8")
  val neonInviteButton: String =
    buttonStyle("rgba(36, 12, 26, 0.92)", "#ff80ab", Magenta, 10.5, "3 8 3 8")
  val neonAcceptButton: String =
    buttonStyle("rgba(10, 38, 22, 0.92)", "#69f0ae", Green, 10.5, "3 8 3 8")
  val neonDeclineButton: String =
    buttonStyle("rgba(42, 10, 16, 0.92)", "#ff8a80", Magenta, 10.5, "3 8 3 8")
  val neonBadgeButton: String =
    buttonStyle("rgba(48, 36, 6, 0.95)", Gold, Gold, 10.5, "3 8 3 8", borderWidth = 1.4)

  def countButton(selected: Boolean): String =
    if selected then buttonStyle("rgba(48, 36, 6, 0.92)", Gold, Gold, 13, "6 14 6 14", 6, 1.8, glow("rgba(255, 213, 79, 0.45)", 8, 0.2))
    else buttonStyle("rgba(10, 20, 32, 0.85)", "#cde8f5", Cyan, 13, "6 14 6 14", 6, 1.2)
