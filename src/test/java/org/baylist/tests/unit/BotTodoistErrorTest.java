package org.baylist.tests.unit;

import org.baylist.dto.telegram.ChatValue;
import org.baylist.dto.telegram.State;
import org.baylist.exception.TodoistApiException;
import org.baylist.service.MenuService;
import org.baylist.service.UserService;
import org.baylist.telegram.Bot;
import org.baylist.telegram.handler.config.CommandChecker;
import org.baylist.telegram.handler.config.DialogHandler;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.User;
import org.telegram.telegrambots.meta.api.objects.chat.Chat;
import org.telegram.telegrambots.meta.api.objects.message.Message;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;

// без Spring и базы: ошибка Todoist не должна оставлять пользователя без ответа
class BotTodoistErrorTest {

	@Test
	void todoistErrorIsReportedToChat() throws Exception {
		UserService userService = mock(UserService.class);
		doAnswer(i -> {
			i.<ChatValue>getArgument(0).setState(State.DEFAULT);
			return null;
		}).when(userService).checkUser(any());
		DialogHandler failing = chatValue -> {
			chatValue.setReplyText("недописанный ответ");
			throw new TodoistApiException("Неверный запрос");
		};

		// Bot сам создаёт клиента и требует токен, поэтому подменяем конструктор
		try (MockedConstruction<OkHttpTelegramClient> clients = mockConstruction(OkHttpTelegramClient.class)) {
			Bot bot = new Bot(userService, mock(CommandChecker.class), mock(MenuService.class), Map.of(State.DEFAULT, failing));

			bot.consume(update());

			ArgumentCaptor<SendMessage> sent = ArgumentCaptor.forClass(SendMessage.class);
			verify(clients.constructed().getFirst()).execute(sent.capture());
			assertThat(sent.getValue().getText()).startsWith("Todoist не выполнил запрос");
		}
	}

	private static Update update() {
		Message message = Message.builder()
				.messageId(1)
				.text("хлеб")
				.chat(Chat.builder().id(1L).type("private").build())
				.from(User.builder().id(1L).firstName("test").isBot(false).build())
				.build();
		Update update = new Update();
		update.setMessage(message);
		return update;
	}
}
