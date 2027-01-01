package org.baylist.telegram;

import feign.FeignException;
import jakarta.annotation.PreDestroy;
import lombok.AccessLevel;
import lombok.experimental.FieldDefaults;
import lombok.extern.slf4j.Slf4j;
import org.baylist.dto.telegram.ChatValue;
import org.baylist.dto.telegram.State;
import org.baylist.exception.TodoistApiException;
import org.baylist.service.MenuService;
import org.baylist.service.UserService;
import org.baylist.telegram.handler.ShopHandler;
import org.baylist.telegram.handler.SuggestionHandler;
import org.baylist.telegram.handler.config.CommandChecker;
import org.baylist.telegram.handler.config.DialogHandler;
import org.springframework.stereotype.Component;
import org.telegram.telegrambots.longpolling.BotSession;
import org.telegram.telegrambots.longpolling.interfaces.LongPollingUpdateConsumer;
import org.telegram.telegrambots.longpolling.starter.AfterBotRegistration;
import org.telegram.telegrambots.longpolling.starter.SpringLongPollingBot;
import org.telegram.telegrambots.longpolling.util.LongPollingSingleThreadUpdateConsumer;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.send.SendRichMessage;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.ReplyKeyboard;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import java.time.Duration;
import java.util.Map;

import static org.baylist.util.Util.removeHtml;
import static org.baylist.util.Util.richToText;
import static org.baylist.util.log.TgLog.inputLog;
import static org.baylist.util.log.TgLog.outputLog;


@Component
@Slf4j
@FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
public class Bot implements SpringLongPollingBot, LongPollingSingleThreadUpdateConsumer {

	private static final int MAX_MESSAGE_LENGTH = 4096; // ограничение Telegram
	static final Duration TAPS_PAUSE = Duration.ofMillis(700); // дольше промежутка между быстрыми нажатиями

	String TOKEN_TG = System.getenv("TOKEN_TG");
	UserService userService;
	MenuService menuService;
	TelegramClient telegramClient;
	CommandChecker commandChecker;
	Map<State, DialogHandler> stateHandlers;
	SuggestionHandler suggestionHandler;
	ShopHandler shopHandler;
	DelayedEdits delayedEdits = new DelayedEdits(TAPS_PAUSE, this::sendEdit);


	public Bot(UserService userService,
	           CommandChecker commandChecker,
	           MenuService menuService,
	           Map<State, DialogHandler> stateHandlers,
	           SuggestionHandler suggestionHandler,
	           ShopHandler shopHandler,
	           TelegramClient telegramClient) {
		this.telegramClient = telegramClient;
		this.suggestionHandler = suggestionHandler;
		this.shopHandler = shopHandler;
		this.userService = userService;
		this.commandChecker = commandChecker;
		this.stateHandlers = stateHandlers;
		this.menuService = menuService;
	}


	@Override
	public void consume(Update update) {
		// блокировка бота, редактирование сообщений и прочие апдейты - игнорируются
		if (!update.hasMessage() && !update.hasCallbackQuery()) {
			return;
		}
		inputLog(update);
		ChatValue chatValue = new ChatValue(update);

		try {
			userService.checkUser(chatValue);
			commandChecker.checkCommandInput(chatValue);
			chooseHandler(chatValue).handle(chatValue);
			if (!chatValue.hasReply()) {
				replyNotUnderstood(chatValue);
			}
		} catch (TodoistApiException | FeignException e) {
			log.error("Todoist не выполнил запрос", e);
			replyTodoistError(chatValue);
		} catch (Exception | LinkageError e) { // что бы ни случилось, молчать нельзя: это выглядит как зависший бот
			log.error("не удалось обработать сообщение", e);
			replyUnexpectedError(chatValue);
		}

		answerCallback(chatValue);
		if (chatValue.getUser() != null) { // пользователя могло не получиться загрузить
			userService.saveUserInDb(chatValue.getUser());
			menuService.defaultMenu(chatValue);
		}
		sendMessageToTelegram(chatValue);
		if (chatValue.getAfterReply() != null) {
			chatValue.getAfterReply().run();
		}
	}


	@Override
	public LongPollingUpdateConsumer getUpdatesConsumer() {
		return this;
	}

	@Override
	public String getBotToken() {
		return TOKEN_TG;
	}

	@AfterBotRegistration
	@SuppressWarnings("unused")
	public void afterRegistration(BotSession botSession) {
		log.info("Registered bot running state is: {}", botSession.isRunning());
		commandChecker.setCommandList(telegramClient);
	}

	@PreDestroy
	public void sendDelayedEdits() {
		delayedEdits.close();
	}

	private DialogHandler chooseHandler(ChatValue chatValue) {
		if (SuggestionHandler.isSuggestion(chatValue)) return suggestionHandler;
		if (ShopHandler.isShop(chatValue)) return shopHandler;
		return stateHandlers.get(chatValue.getState());
	}

	// без этого ответа Telegram ещё долго показывает на нажатой кнопке загрузку
	private void answerCallback(ChatValue chatValue) {
		if (!chatValue.isCallback()) return;
		String alert = chatValue.getCallbackAnswer();
		try {
			telegramClient.execute(AnswerCallbackQuery.builder()
					.callbackQueryId(chatValue.getUpdate().getCallbackQuery().getId())
					.text(alert != null ? alert : chatValue.getCallbackToast())
					.showAlert(alert != null)
					.build());
		} catch (TelegramApiException e) {
			log.warn("не удалось ответить на нажатие кнопки: {}", e.getMessage());
		}
	}

	private static void replyNotUnderstood(ChatValue chatValue) {
		if (chatValue.isCallback()) {
			chatValue.setCallbackAnswer("эта кнопка своё уже отработала и ушла на покой. свежие кнопки живут тут: /menu");
		} else {
			chatValue.setReplyText("""
					красиво написано, но сейчас я жду, что ты нажмёшь на кнопку
					
					/menu - главное меню
					/default - режим ввода задач""");
		}
	}

	private static void replyUnexpectedError(ChatValue chatValue) {
		resetReply(chatValue);
		chatValue.setReplyText("""
				у-у-упс, что-то сломалось :(
				это не ты, это я
				
				попробуй ещё раз чуть позже, вдруг само починится
				а если не починится - жалуйся, не стесняйся
				
				/menu - главное меню
				/default - режим ввода задач
				/report - сообщить об ошибке""");
	}

	// начатый ответ мог остаться от прерванной обработки
	private static void resetReply(ChatValue chatValue) {
		chatValue.setEditMessage(null);
		chatValue.setRichMessage(null);
		chatValue.setForwardMessage(null);
		chatValue.setCallbackAnswer(null);
		chatValue.setCallbackToast(null);
		chatValue.setEditAfterTaps(false);
		chatValue.setAfterReply(null);
		chatValue.getMessage().setReplyMarkup(null);
		chatValue.getMessage().setParseMode(null);
	}

	private static void replyTodoistError(ChatValue chatValue) {
		resetReply(chatValue);
		chatValue.setReplyText("""
				Todoist не выполнил запрос, поэтому задачи могли добавиться не все
				
				попробуй отправить список ещё раз чуть позже: то, что уже добавилось, не задвоится""");
	}

	private void sendMessageToTelegram(ChatValue chatValue) {

		try {
			if (chatValue.getEditMessage() != null) {
				if (chatValue.isEditAfterTaps()) {
					delayedEdits.later(chatValue.getEditMessage());
				} else {
					delayedEdits.now(chatValue.getEditMessage());
				}
			} else if (chatValue.getRichMessage() != null) {
				sendRich(chatValue.getRichMessage());
			} else if (!chatValue.isCallback() || !chatValue.getMessage().getText().isEmpty()) { // на кнопку можно ответить и без сообщения
				sendNew(chatValue.getMessage());
				if (chatValue.getForwardMessage() != null) {
					telegramClient.execute(chatValue.getForwardMessage());
				}
			}
		} catch (TelegramApiException e) {
			log.error("не удалось отправить ответ", e);
		}
	}

	private void sendEdit(EditMessageText edit) {
		try {
			tryEdit(edit);
		} catch (TelegramApiException e) {
			log.error("не удалось изменить сообщение", e);
		}
	}

	private void tryEdit(EditMessageText edit) throws TelegramApiException {
		try {
			telegramClient.execute(outputLog(edit));
		} catch (TelegramApiRequestException e) {
			if (!isRejected(e)) throw e;
			if (String.valueOf(e.getApiResponse()).contains("message is not modified")) return; // там уже то, что нужно
			log.error("Telegram не принял правку сообщения, отправляю новым", e);
			if (edit.getRichMessage() != null) {
				sendRich(SendRichMessage.builder()
						.chatId(edit.getChatId())
						.richMessage(edit.getRichMessage())
						.replyMarkup(edit.getReplyMarkup())
						.build());
			} else {
				sendPlain(edit.getChatId(), edit.getText(), edit.getParseMode(), edit.getReplyMarkup());
			}
		}
	}

	private void sendRich(SendRichMessage message) throws TelegramApiException {
		try {
			telegramClient.execute(outputLog(message));
		} catch (TelegramApiRequestException e) {
			if (!isRejected(e)) throw e;
			log.error("Telegram не принял сообщение с кнопками в тексте, отправляю обычным", e);
			sendPlain(message.getChatId(), richToText(message.getRichMessage().getHtml()), null, message.getReplyMarkup());
		}
	}

	private void sendNew(SendMessage message) throws TelegramApiException {
		try {
			telegramClient.execute(outputLog(message));
		} catch (TelegramApiRequestException e) {
			if (!isRejected(e)) throw e;
			log.error("Telegram не принял сообщение, отправляю без разметки", e);
			sendPlain(message.getChatId(), message.getText(), message.getParseMode(), message.getReplyMarkup());
		}
	}

	// запрос дошёл, но не понравился. при сбое сети повторять нельзя: сообщение могло уже отправиться
	private static boolean isRejected(TelegramApiRequestException e) {
		return Integer.valueOf(400).equals(e.getErrorCode());
	}

	private void sendPlain(String chatId, String text, String parseMode, ReplyKeyboard keyboard) throws TelegramApiException {
		String plain = parseMode == null ? text : removeHtml(text);
		telegramClient.execute(SendMessage.builder()
				.chatId(chatId)
				.text(plain.length() <= MAX_MESSAGE_LENGTH ? plain : plain.substring(0, MAX_MESSAGE_LENGTH - 1) + "…")
				.replyMarkup(keyboard)
				.build());
	}

}
