package it.unibo.parabellum
package view

import protocol.MatchIds
import session.{OnlineAccount, OnlineSessions}
import scalafx.geometry.{Insets, Pos}
import scalafx.scene.Node
import scalafx.scene.control.{Button, Label, TextField}
import scalafx.scene.image.{Image, ImageView}
import scalafx.scene.layout.{HBox, Region, StackPane, VBox}

/** Lobby screen for creating or joining an online match as the logged-in account. */
class OnlineView(
    account: OnlineAccount,
    friends: Seq[String],
    onJoin: String => Unit,
    onCreate: (String, Seq[String], Int) => Unit,
    onBack: () => Unit
) extends StackPane:

  private val backgroundUrl = Option(getClass.getResource("/GameMenu.jpeg"))
    .getOrElse(throw new RuntimeException("File /GameMenu.jpeg not found in resources"))

  private val backgroundView = new ImageView(new Image(backgroundUrl.toExternalForm)):
    fitWidth <== OnlineView.this.width
    fitHeight <== OnlineView.this.height
    preserveRatio = false

  private val subtitleStyle = "-fx-text-fill: #cde8f5; -fx-font-size: 12.5pt;"

  private def textInput(initial: String, hint: String = ""): TextField =
    new TextField { text = initial; promptText = hint; style = UiTheme.neonField; prefWidth = 240; maxWidth = 240 }

  private def row(labelText: String, field: TextField): HBox =
    val label = new Label(labelText):
      style = "-fx-text-fill: #e8f8ff; -fx-font-size: 13pt; -fx-font-weight: bold;"
      minWidth = 240
      alignment = Pos.CenterRight
    new HBox { alignment = Pos.Center; spacing = 12; children = List[Node](label, field) }

  private val matchField = textInput("game-1")
  private val othersField = textInput("", "luca,marco")
  private val soldiersField = textInput("1")

  private val messageLabel = new Label(""):
    style = "-fx-text-fill: #ffd54f; -fx-font-size: 12pt; -fx-font-weight: bold;"
    wrapText = true

  private val joinButton = new Button("Join") { style = UiTheme.neonActionButton; onAction = _ => joinPressed() }
  private val createButton = new Button("Create and join") { style = UiTheme.neonAccentActionButton; onAction = _ => createPressed() }
  private val backButton = new Button("Back") { style = UiTheme.neonActionButton; onAction = _ => onBack() }

  private def read(field: TextField): String = field.text.value.trim

  private def joinPressed(): Unit =
    val matchId = read(matchField)
    if !MatchIds.isValid(matchId) then showMessage(s"The match name is not valid: ${MatchIds.Rule}")
    else { showMessage(""); onJoin(matchId) }

  private def createPressed(): Unit =
    val matchId = read(matchField)
    val players = OnlineSessions.playersOf(account.username, read(othersField).split(",").toSeq)
    if !MatchIds.isValid(matchId) then showMessage(s"The match name is not valid: ${MatchIds.Rule}")
    else if players.size < 2 then showMessage("Write the username of at least one other player (separated by commas)")
    else
      read(soldiersField).toIntOption match
        case None           => showMessage("The soldiers have to be a number")
        case Some(soldiers) => showMessage(""); onCreate(matchId, players.tail, soldiers)

  def showMessage(message: String): Unit = messageLabel.text = message

  def setBusy(busy: Boolean): Unit =
    joinButton.disable = busy
    createButton.disable = busy
    backButton.disable = busy
    messageLabel.text = if busy then "Connecting..." else ""

  private def addFriendToMatch(friend: String): Unit =
    val current = read(othersField).split(",").toSeq.map(_.trim).filter(_.nonEmpty)
    if !current.exists(_.equalsIgnoreCase(friend)) then othersField.text = (current :+ friend).mkString(",")

  private val friendChips: Option[HBox] =
    Option.when(friends.nonEmpty) {
      val label = new Label("Add friend:") { style = subtitleStyle }
      val chips = friends.take(6).map(name => new Button(s"+ $name") { style = UiTheme.neonSmallButton; onAction = _ => addFriendToMatch(name) })
      new HBox { alignment = Pos.Center; spacing = 6; children = label +: chips }
    }

  private val card = new VBox:
    alignment = Pos.Center
    spacing = 12
    padding = Insets(26, 36, 26, 36)
    style = UiTheme.neonPanel
    maxWidth = Region.USE_PREF_SIZE
    maxHeight = Region.USE_PREF_SIZE
    children = List[Node](
      new Label("Play online") { style = "-fx-text-fill: #00e5ff; -fx-font-size: 24pt; -fx-font-weight: bold;" },
      new Label(s"Playing as ${account.username} on ${account.server}") { style = subtitleStyle },
      row("Match name:", matchField),
      row("Other players (to create):", othersField)
    ) ++ friendChips.toList ++ List[Node](
      row("Soldiers each (to create):", soldiersField),
      new HBox { alignment = Pos.Center; spacing = 12; children = List[Node](joinButton, createButton, backButton) },
      messageLabel
    )

  children = List(backgroundView, card)
