package it.unibo.parabellum
package view

/** Shared neon sci-fi styles matching the Parabellum visual theme. */
object UiTheme:

  val Cyan = "#00e5ff"
  val Magenta = "#ff2a6d"
  val Gold = "#ffd54f"
  val Green = "#00e676"

  val neonField: String =
    """-fx-background-color: rgba(10, 18, 30, 0.88);
      |-fx-text-fill: #e8f8ff;
      |-fx-prompt-text-fill: #6c8ea4;
      |-fx-border-color: #00e5ff;
      |-fx-border-width: 1.6;
      |-fx-border-radius: 6;
      |-fx-background-radius: 6;
      |-fx-padding: 6 10 6 10;
      |-fx-font-size: 13pt;
      |-fx-effect: dropshadow(gaussian, rgba(0, 229, 255, 0.42), 8, 0.15, 0, 0);""".stripMargin

  val neonFieldCompact: String =
    """-fx-background-color: rgba(10, 18, 30, 0.90);
      |-fx-text-fill: #e8f8ff;
      |-fx-prompt-text-fill: #6c8ea4;
      |-fx-border-color: #00e5ff;
      |-fx-border-width: 1.4;
      |-fx-border-radius: 5;
      |-fx-background-radius: 5;
      |-fx-padding: 4 8 4 8;
      |-fx-font-size: 11pt;
      |-fx-effect: dropshadow(gaussian, rgba(0, 229, 255, 0.35), 6, 0.15, 0, 0);""".stripMargin

  val neonPanel: String =
    """-fx-background-color: rgba(8, 14, 24, 0.80);
      |-fx-background-radius: 12;
      |-fx-border-color: #00e5ff;
      |-fx-border-width: 1.5;
      |-fx-border-radius: 12;
      |-fx-effect: dropshadow(gaussian, rgba(0, 229, 255, 0.30), 12, 0.15, 0, 0);""".stripMargin

  val neonInviteCard: String =
    """-fx-background-color: rgba(28, 10, 24, 0.88);
      |-fx-background-radius: 8;
      |-fx-border-color: #ff2a6d;
      |-fx-border-width: 1.5;
      |-fx-border-radius: 8;
      |-fx-effect: dropshadow(gaussian, rgba(255, 42, 109, 0.45), 10, 0.2, 0, 0);""".stripMargin

  val neonPrimaryButton: String =
    """-fx-background-color: rgba(10, 22, 36, 0.90);
      |-fx-text-fill: #e8f8ff;
      |-fx-font-size: 17pt;
      |-fx-font-weight: bold;
      |-fx-padding: 9 32 9 32;
      |-fx-border-color: #00e5ff;
      |-fx-border-width: 1.8;
      |-fx-border-radius: 8;
      |-fx-background-radius: 8;
      |-fx-cursor: hand;
      |-fx-effect: dropshadow(gaussian, rgba(0, 229, 255, 0.45), 10, 0.15, 0, 0);""".stripMargin

  val neonAccentButton: String =
    """-fx-background-color: rgba(34, 10, 26, 0.92);
      |-fx-text-fill: #ffe8f0;
      |-fx-font-size: 17pt;
      |-fx-font-weight: bold;
      |-fx-padding: 9 32 9 32;
      |-fx-border-color: #ff2a6d;
      |-fx-border-width: 1.8;
      |-fx-border-radius: 8;
      |-fx-background-radius: 8;
      |-fx-cursor: hand;
      |-fx-effect: dropshadow(gaussian, rgba(255, 42, 109, 0.45), 10, 0.15, 0, 0);""".stripMargin

  val neonActionButton: String =
    """-fx-background-color: rgba(10, 22, 36, 0.90);
      |-fx-text-fill: #e8f8ff;
      |-fx-font-size: 14pt;
      |-fx-font-weight: bold;
      |-fx-padding: 7 20 7 20;
      |-fx-border-color: #00e5ff;
      |-fx-border-width: 1.5;
      |-fx-border-radius: 7;
      |-fx-background-radius: 7;
      |-fx-cursor: hand;
      |-fx-effect: dropshadow(gaussian, rgba(0, 229, 255, 0.35), 8, 0.15, 0, 0);""".stripMargin

  val neonPanelButton: String =
    """-fx-background-color: rgba(10, 22, 36, 0.92);
      |-fx-text-fill: #e8f8ff;
      |-fx-font-size: 11.5pt;
      |-fx-font-weight: bold;
      |-fx-padding: 5 14 5 14;
      |-fx-border-color: #00e5ff;
      |-fx-border-width: 1.4;
      |-fx-border-radius: 6;
      |-fx-background-radius: 6;
      |-fx-cursor: hand;""".stripMargin

  val neonSmallButton: String =
    """-fx-background-color: rgba(12, 24, 38, 0.92);
      |-fx-text-fill: #e8f8ff;
      |-fx-font-size: 10.5pt;
      |-fx-font-weight: bold;
      |-fx-padding: 3 8 3 8;
      |-fx-border-color: #00e5ff;
      |-fx-border-width: 1.2;
      |-fx-border-radius: 5;
      |-fx-background-radius: 5;
      |-fx-cursor: hand;""".stripMargin

  val neonInviteButton: String =
    """-fx-background-color: rgba(36, 12, 26, 0.92);
      |-fx-text-fill: #ff80ab;
      |-fx-font-size: 10.5pt;
      |-fx-font-weight: bold;
      |-fx-padding: 3 8 3 8;
      |-fx-border-color: #ff2a6d;
      |-fx-border-width: 1.2;
      |-fx-border-radius: 5;
      |-fx-background-radius: 5;
      |-fx-cursor: hand;""".stripMargin

  val neonAcceptButton: String =
    """-fx-background-color: rgba(10, 38, 22, 0.92);
      |-fx-text-fill: #69f0ae;
      |-fx-font-size: 10.5pt;
      |-fx-font-weight: bold;
      |-fx-padding: 3 8 3 8;
      |-fx-border-color: #00e676;
      |-fx-border-width: 1.2;
      |-fx-border-radius: 5;
      |-fx-background-radius: 5;
      |-fx-cursor: hand;""".stripMargin

  val neonDeclineButton: String =
    """-fx-background-color: rgba(42, 10, 16, 0.92);
      |-fx-text-fill: #ff8a80;
      |-fx-font-size: 10.5pt;
      |-fx-font-weight: bold;
      |-fx-padding: 3 8 3 8;
      |-fx-border-color: #ff2a6d;
      |-fx-border-width: 1.2;
      |-fx-border-radius: 5;
      |-fx-background-radius: 5;
      |-fx-cursor: hand;""".stripMargin

  val neonBadgeButton: String =
    """-fx-background-color: rgba(48, 36, 6, 0.95);
      |-fx-text-fill: #ffd54f;
      |-fx-font-size: 10.5pt;
      |-fx-font-weight: bold;
      |-fx-padding: 3 8 3 8;
      |-fx-border-color: #ffd54f;
      |-fx-border-width: 1.4;
      |-fx-border-radius: 5;
      |-fx-background-radius: 5;
      |-fx-cursor: hand;""".stripMargin

  def countButton(selected: Boolean): String =
    if selected then
      """-fx-background-color: rgba(48, 36, 6, 0.92);
        |-fx-text-fill: #ffd54f;
        |-fx-font-size: 13pt;
        |-fx-font-weight: bold;
        |-fx-padding: 6 14 6 14;
        |-fx-border-color: #ffd54f;
        |-fx-border-width: 1.8;
        |-fx-border-radius: 6;
        |-fx-background-radius: 6;
        |-fx-cursor: hand;
        |-fx-effect: dropshadow(gaussian, rgba(255, 213, 79, 0.45), 8, 0.2, 0, 0);""".stripMargin
    else
      """-fx-background-color: rgba(10, 20, 32, 0.85);
        |-fx-text-fill: #cde8f5;
        |-fx-font-size: 13pt;
        |-fx-font-weight: bold;
        |-fx-padding: 6 14 6 14;
        |-fx-border-color: #00e5ff;
        |-fx-border-width: 1.2;
        |-fx-border-radius: 6;
        |-fx-background-radius: 6;
        |-fx-cursor: hand;""".stripMargin
