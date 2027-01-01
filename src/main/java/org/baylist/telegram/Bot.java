package org.baylist.telegram;

import feign.FeignException;
import lombok.AccessLevel;
import lombok.experimental.FieldDefaults;
import lombok.extern.slf4j.Slf4j;
import org.baylist.dto.telegram.ChatValue;
import org.baylist.dto.telegram.State;
import org.baylist.exception.TodoistApiException;
import org.baylist.service.MenuService;
import org.baylist.service.UserService;
import org.baylist.telegram.handler.SuggestionHandler;
import org.baylist.telegram.handler.config.CommandChecker;
import org.baylist.telegram.handler.config.DialogHandler;
import org.springframework.stereotype.Component;
import org.telegram.telegrambots.longpolling.BotSession;
import org.telegram.telegrambots.longpolling.interfaces.LongPollingUpdateConsumer;
import org.telegram.telegrambots.longpolling.starter.AfterBotRegistration;
import org.telegram.telegrambots.longpolling.starter.SpringLongPollingBot;
import org.telegram.telegrambots.longpolling.util.LongPollingSingleThreadUpdateConsumer;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import java.util.Map;

import static org.baylist.util.log.TgLog.inputLog;
import static org.baylist.util.log.TgLog.outputLog;


@Component
@Slf4j
@FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
public class Bot implements SpringLongPollingBot, LongPollingSingleThreadUpdateConsumer {

	String TOKEN_TG = System.getenv("TOKEN_TG");
	UserService userService;
	MenuService menuService;
	TelegramClient telegramClient;
	CommandChecker commandChecker;
	Map<State, DialogHandler> stateHandlers;
	SuggestionHandler suggestionHandler;


	public Bot(UserService userService,
	           CommandChecker commandChecker,
	           MenuService menuService,
	           Map<State, DialogHandler> stateHandlers,
	           SuggestionHandler suggestionHandler,
	           TelegramClient telegramClient) {
		this.telegramClient = telegramClient;
		this.suggestionHandler = suggestionHandler;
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
		userService.checkUser(chatValue);
		commandChecker.checkCommandInput(chatValue);
		DialogHandler handler = SuggestionHandler.isSuggestion(chatValue)
				? suggestionHandler
				: stateHandlers.get(chatValue.getState());

		try {
			handler.handle(chatValue);
		} catch (TodoistApiException | FeignException e) {
			log.error("Todoist не выполнил запрос", e);
			replyTodoistError(chatValue);
		}

		userService.saveUserInDb(chatValue.getUser());

		menuService.defaultMenu(chatValue);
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

	private void replyTodoistError(ChatValue chatValue) {
		// начатый ответ мог остаться от прерванной обработки
		chatValue.setEditMessage(null);
		chatValue.setForwardMessage(null);
		chatValue.setReplyText("""
				Todoist не выполнил запрос, поэтому задачи могли добавиться не все
				
				попробуй отправить список ещё раз чуть позже: то, что уже добавилось, не задвоится""");
	}

	private void sendMessageToTelegram(ChatValue chatValue) {

		try {
			if (chatValue.getEditMessage() != null) {
				telegramClient.execute(outputLog(chatValue.getEditMessage()));
			} else {
				telegramClient.execute(outputLog(chatValue.getMessage()));
				if (chatValue.getForwardMessage() != null) {
					telegramClient.execute(chatValue.getForwardMessage());
				}
			}
		} catch (TelegramApiException e) {
			log.error(e.getMessage());
		}
	}

}
