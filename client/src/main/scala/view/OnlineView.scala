package it.unibo.parabellum
package view

import protocol.MatchIds
import session.{OnlineAccount, OnlineSessions}
import scalafx.geometry.{Insets, Pos}
import scalafx.scene.Node
import scalafx.scene.control.{Button, Label, TextField}
import scalafx.scene.image.{Image, ImageView}
import scalafx.scene.layout.{HBox, Region, StackPane, VBox}

/**
 * The screen where a user that is logged in plays on a server: he joins a match that is already there,
 * or starts a new one with other players and plays it. He always plays as his own account.
 */
class OnlineView(
    account: OnlineAccount,
    friends: Seq[String],
    onJoin: String => Unit,
    onCreate: (String, Seq[String], Int) => Unit,
    onBack: () => Unit
) extends StackPane:

  private val backgroundUrl = getClass.getResource("/GameMenu.jpeg")
  if backgroundUrl == null then
    throw new RuntimeException("File /GameMenu.jpeg not found in resources")

  private val backgroundImage = new Image(backgroundUrl.toExternalForm)

  private val backgroundView = new ImageView(backgroundImage):
    fitWidth <== OnlineView.this.width
    fitHeight <== OnlineView.this.height
    preserveRatio = false

  private val titleStyle = "-fx-text-fill: #00e5ff; -fx-font-size: 24pt; -fx-font-weight: bold;"
  private val subtitleStyle = "-fx-text-fill: #cde8f5; -fx-font-size: 12.5pt;"
  private val rowLabelStyle = "-fx-text-fill: #e8f8ff; -fx-font-size: 13pt; -fx-font-weight: bold;"
  private val messageStyle = "-fx-text-fill: #ffd54f; -fx-font-size: 12pt; -fx-font-weight: bold;"

  private def textInput(startingText: String, hint: String = ""): TextField =
    new TextField:
      text = startingText
      promptText = hint
      style = UiTheme.neonField
      prefWidth = 240
      maxWidth = 240

  private def row(labelText: String, field: TextField): HBox =
    val rowLabel = new Label(labelText):
      style = rowLabelStyle
      minWidth = 240
      alignment = Pos.CenterRight
    new HBox:
      alignment = Pos.Center
      spacing = 12
      children = List[Node](rowLabel, field)

  private val matchField = textInput("game-1")
  private val othersField = textInput("", "luca,marco")
  private val soldiersField = textInput("1")

  private val messageLabel = new Label(""):
    style = messageStyle
    wrapText = true

  private val joinButton = new Button("Join"):
    style = UiTheme.neonActionButton
    onAction = _ => joinPressed()

  private val createButton = new Button("Create and join"):
    style = UiTheme.neonActionButton.replace("#00e5ff", "#ff2a6d").replace("rgba(10, 22, 36", "rgba(34, 10, 26")
    onAction = _ => createPressed()

  private val backButton = new Button("Back"):
    style = UiTheme.neonActionButton
    onAction = _ => onBack()

  private def read(field: TextField): String = field.text.value.trim

  private def joinPressed(): Unit =
    val matchId = read(matchField)
    if !MatchIds.isValid(matchId) then showMessage(s"The match name is not valid: ${MatchIds.Rule}")
    else
      showMessage("")
      onJoin(matchId)

  private def createPressed(): Unit =
    val matchId = read(matchField)
    val others = read(othersField).split(",").toSeq
    val players = OnlineSessions.playersOf(account.username, others)
    if !MatchIds.isValid(matchId) then showMessage(s"The match name is not valid: ${MatchIds.Rule}")
    else if players.size < 2 then showMessage("Write the username of at least one other player (separated by commas)")
    else
      read(soldiersField).toIntOption match
        case None => showMessage("The soldiers have to be a number")
        case Some(soldiers) =>
          showMessage("")
          onCreate(matchId, players.tail, soldiers)

  /** Shows a message to the user, for example why a connection failed. An empty message removes it. */
  def showMessage(message: String): Unit =
    messageLabel.text = message

  /** While the client is talking to the server the buttons are disabled, so that nothing is done twice. */
  def setBusy(busy: Boolean): Unit =
    joinButton.disable = busy
    createButton.disable = busy
    backButton.disable = busy
    messageLabel.text = if busy then "Connecting..." else ""

  private val heading = new Label("Play online"):
    style = titleStyle

  private val playingAs = new Label(s"Playing as ${account.username} on ${account.server}"):
    style = subtitleStyle

  private def addFriendToMatch(friend: String): Unit =
    val current = read(othersField).split(",").toSeq.map(_.trim).filter(_.nonEmpty)
    if !current.exists(_.equalsIgnoreCase(friend)) then
      othersField.text = (current :+ friend).mkString(",")

  private val friendChips: Option[HBox] =
    Option.when(friends.nonEmpty) {
      val label = new Label("Add friend:"):
        style = subtitleStyle
      val chips = friends.take(6).map: name =>
        new Button(s"+ $name"):
          style = UiTheme.neonSmallButton
          onAction = _ => addFriendToMatch(name)
      new HBox:
        alignment = Pos.Center
        spacing = 6
        children = label +: chips
    }

  private val buttons = new HBox:
    alignment = Pos.Center
    spacing = 12
    children = List[Node](joinButton, createButton, backButton)

  private val card = new VBox:
    alignment = Pos.Center
    spacing = 12
    padding = Insets(26, 36, 26, 36)
    style = UiTheme.neonPanel
    maxWidth = Region.USE_PREF_SIZE
    maxHeight = Region.USE_PREF_SIZE
    children = List[Node](
      heading,
      playingAs,
      row("Match name:", matchField),
      row("Other players (to create):", othersField)
    ) ++ friendChips.toList ++ List[Node](
      row("Soldiers each (to create):", soldiersField),
      buttons,
      messageLabel
    )

  children = List(backgroundView, card)
