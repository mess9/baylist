package org.baylist.tests.unit;

import org.baylist.db.entity.User;
import org.baylist.dto.telegram.ChatValue;
import org.baylist.dto.telegram.State;
import org.baylist.dto.todoist.ProjectDto;
import org.baylist.dto.todoist.TodoistState;
import org.baylist.dto.todoist.api.Project;
import org.baylist.dto.todoist.api.Section;
import org.baylist.dto.todoist.api.TaskResponse;
import org.baylist.exception.TodoistApiException;
import org.baylist.service.MarksBuffer;
import org.baylist.service.MenuService;
import org.baylist.service.ShopService;
import org.baylist.service.TodoistService;
import org.baylist.service.UserService;
import org.baylist.telegram.Bot;
import org.baylist.telegram.handler.ShopHandler;
import org.baylist.telegram.handler.SuggestionHandler;
import org.baylist.telegram.handler.config.CommandChecker;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.send.SendRichMessage;
import org.telegram.telegrambots.meta.api.methods.updates.GetUpdates;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.ApiResponse;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.chat.Chat;
import org.telegram.telegrambots.meta.api.objects.message.InaccessibleMessage;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;
import org.telegram.telegrambots.meta.generics.TelegramClient;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.baylist.util.Util.richToText;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

// без Spring, базы и Todoist: список покупок с галочками
class ShopTest {

	private static final User ME = new User(1L, "Я", null, "token", null, null, false);
	private static final User FRIEND = new User(2L, "Друг", null, "token2", null, null, false);

	private static final ObjectMapper JSON = JsonMapper.shared();
	private static final Pattern BUTTON = Pattern.compile("<tg-button [^>]*data=\"([^\"]*)\">(.*?)</tg-button>");

	private final MarksBuffer buffer = mock(MarksBuffer.class);
	private final TodoistService todoist = mock(TodoistService.class);
	private final ShopService service = new ShopService(todoist, buffer);
	private ShopHandler handler = new ShopHandler(service, todoist);

	ShopTest() {
		when(todoist.checkRecipients(any())).thenReturn(List.of(ME));
		when(todoist.getBuylistProjectDto(any())).thenReturn(project(
				task("t1", "батарейки", null), task("t2", "молоко", "s1"), task("t3", "сыр", "s1"),
				task("t4", "корм для кошки с индейкой", "s1")));
	}

	@Test
	void listIsGroupedByCategory() {
		assertThat(richToText(open()).lines().filter(l -> !l.isBlank())).containsExactly(
				"🛒 Список покупок", "куплено 0 из 4",
				"Без категории", "○ батарейки",
				"Молочка", "○ молоко", "○ сыр", "○ корм для кошки с индейкой");
		assertThat(command().getRichMessage().getReplyMarkup().toString()).contains("обновить", "готово");
	}

	@Test
	void tapMarksTaskAndSecondTapReturnsIt() {
		String bought = html(press(open(), "○ молоко"));
		verify(buffer).add(ME, "t2", true, 5L);
		assertThat(bought).contains("куплено 1 из 4", bought("молоко"));

		String returned = html(press(bought, bought("молоко")));
		verify(buffer).add(ME, "t2", false, 5L);
		assertThat(returned).contains("куплено 0 из 4", "○ молоко");
	}

	// вместе со вторым нажатием пришёл список, где первой галочки ещё нет
	@Test
	void fastTapsDoNotLoseMarks() {
		String stale = open();
		press(stale, "○ молоко");

		assertThat(html(press(stale, "○ сыр"))).contains("куплено 2 из 4", bought("молоко"), bought("сыр"));
	}

	@Test
	void tapIsConfirmedAtOnceWhileListWaits() {
		ChatValue tap = press(open(), "○ молоко");
		assertThat(tap.getCallbackToast()).isEqualTo("✅ молоко · куплено 1 из 4");
		assertThat(tap.isEditAfterTaps()).isTrue();

		ChatValue back = press(html(tap), bought("молоко"));
		assertThat(back.getCallbackToast()).isEqualTo("вернул в список: молоко · куплено 0 из 4");
		assertThat(press(html(tap), "🔄 обновить").isEditAfterTaps()).isFalse();
		assertThat(press(html(tap), "🏁 готово").isEditAfterTaps()).isFalse();
	}

	// пока Telegram показывает анимацию правки, следующие нажатия пропадают
	@Test
	void fastTapsCauseSingleEdit() throws Exception {
		TelegramClient telegram = mock(TelegramClient.class);
		Bot bot = bot(telegram);
		String list = open();
		tap(bot, list, "○ молоко");
		tap(bot, list, "○ сыр");
		tap(bot, list, "○ батарейки");
		verify(telegram, never()).execute(any(EditMessageText.class));

		bot.sendDelayedEdits();

		ArgumentCaptor<EditMessageText> edit = ArgumentCaptor.forClass(EditMessageText.class);
		verify(telegram).execute(edit.capture());
		assertThat(edit.getValue().getRichMessage().getHtml()).contains("куплено 3 из 4");
	}

	@Test
	void finishCancelsWaitingEdit() throws Exception {
		TelegramClient telegram = mock(TelegramClient.class);
		Bot bot = bot(telegram);
		String list = open();
		tap(bot, list, "○ молоко");
		tap(bot, list, "🏁 готово");

		bot.sendDelayedEdits();

		ArgumentCaptor<EditMessageText> edit = ArgumentCaptor.forClass(EditMessageText.class);
		verify(telegram).execute(edit.capture());
		assertThat(edit.getValue().getRichMessage().getHtml()).contains("куплено 1 из 4", "осталось:");
	}

	@Test
	void categoriesAreSeparatedAndEmojiIsNotBroken() {
		when(todoist.getBuylistProjectDto(any())).thenReturn(project(task("t1", "чай 👨‍👩‍👧 & ёж", null), task("t2", "сыр", "s1")));
		String list = open();
		assertThat(list).contains("<hr/><h4>Без категории</h4>", "<hr/><h4>Молочка</h4>");

		String bought = html(press(list, "○ чай 👨‍👩‍👧 &amp; ёж"));
		assertThat(bought).contains("👨‍👩‍👧");
		handler = new ShopHandler(service, todoist);
		assertThat(html(handle(received("shop:1:return:t1", bought), ME))).isEqualTo(list);
	}

	@Test
	void marksSurviveRestart() {
		String shown = html(press(open(), "○ молоко"));
		handler = new ShopHandler(service, todoist);

		assertThat(html(press(shown, "○ сыр")))
				.isEqualTo(shown.replace("куплено 1", "куплено 2").replace("buy:t3", "return:t3").replace("○ сыр", bought("сыр")));
	}

	// такие списки ещё висят в чатах: обычный текст и кнопки под ним
	@Test
	void oldStyleListIsReplacedWithNewOne() {
		ChatValue chatValue = handle(query("shop:1:buy:t2"), ME);

		verify(buffer).add(ME, "t2", true, 5L);
		assertThat(html(chatValue)).contains("<tg-button ");
	}

	@Test
	void specialCharactersAreEscapedAndRestored() {
		when(todoist.getBuylistProjectDto(any())).thenReturn(project(task("t1", "сыр <b> & \"ко\"", null), task("t2", "хлеб", null)));
		String list = open();
		assertThat(list).contains("сыр &lt;b&gt; &amp; \"ко\"");
		handler = new ShopHandler(service, todoist);

		assertThat(html(press(list, "○ хлеб"))).contains("сыр &lt;b&gt; &amp; \"ко\"");
	}

	@Test
	void todoistErrorOnRefreshIsReported() {
		String list = open();
		when(todoist.getBuylistProjectDto(any())).thenThrow(new TodoistApiException("нет"));
		ChatValue chatValue = press(list, "🔄 обновить");

		assertThat(chatValue.getEditMessage()).isNull();
		assertThat(chatValue.getCallbackAnswer()).contains("Todoist не выполнил запрос");
	}

	@Test
	void finishShowsWhatIsLeft() {
		EditMessageText finish = press(html(press(open(), "○ молоко")), "🏁 готово").getEditMessage();

		assertThat(finish.getRichMessage().getHtml()).contains("куплено 1 из 4", "осталось:", "○ сыр")
				.doesNotContain("молоко", "tg-button");
		assertThat(finish.getReplyMarkup()).isNull();
		verify(buffer).sendSoon(ME);
	}

	@Test
	void refreshTakesListFromTodoist() {
		String list = open();
		when(todoist.getBuylistProjectDto(any())).thenReturn(project(task("t9", "хлеб", null)));

		assertThat(html(press(list, "🔄 обновить"))).contains("○ хлеб").doesNotContain("молоко");
	}

	@Test
	void oldMessageWithoutContentIsReloaded() {
		CallbackQuery query = query("shop:1:buy:t2");
		query.setMessage(InaccessibleMessage.builder().chat(chat()).messageId(7).date(0).build());

		ChatValue chatValue = handle(query, ME);

		verify(buffer).add(ME, "t2", true, 5L);
		assertThat(html(chatValue)).contains("куплено 0 из 4");
	}

	@Test
	void formerFriendCannotCloseTasks() {
		ChatValue chatValue = handle(query("shop:2:buy:t2"), ME);

		assertThat(chatValue.getCallbackAnswer()).contains("недоступен");
		verifyNoInteractions(buffer);
	}

	@Test
	void ownerIsChosenWhenThereAreSeveral() {
		when(todoist.checkRecipients(any())).thenReturn(List.of(FRIEND, ME));
		assertThat(command().getMessage().getReplyMarkup().toString()).contains("Друг", "shop:2:open", "shop:1:open");

		String friendList = handle(query("shop:2:open"), ME).getRichMessage().getRichMessage().getHtml();
		assertThat(friendList).contains("Список покупок: Друг");
		press(friendList, "○ молоко");
		verify(buffer).add(FRIEND, "t2", true, 5L);
	}

	@Test
	void hugeListFitsTelegramLimits() {
		when(todoist.getBuylistProjectDto(any())).thenReturn(project(IntStream.range(0, 150)
				.mapToObj(i -> task("6X7rM8997g3RQmvh", "я".repeat(200), i % 2 == 0 ? "s1" : null))
				.toArray(TaskResponse[]::new)));
		String list = open();

		assertThat(BUTTON.matcher(list).results().toList()).hasSize(100)
				.allMatch(b -> b.group(1).getBytes().length <= 64);
		assertThat(list).contains("ещё 50, появятся после");
		handler = new ShopHandler(service, todoist);
		assertThat(html(press(list, "○ " + "я".repeat(39) + "…"))).contains("ещё 50, появятся после");
	}

	@Test
	void emptyAndMissingProject() {
		when(todoist.getBuylistProjectDto(any())).thenReturn(project());
		assertThat(open()).contains("открытых задач нет");

		when(todoist.getBuylistProjectDto(any())).thenReturn(new ProjectDto());
		assertThat(command().getMessage().getText()).contains("/start");
	}

	@Test
	void botAnswersTapInAnyStateWithoutExtraMessages() throws Exception {
		TelegramClient telegram = mock(TelegramClient.class);
		UserService userService = mock(UserService.class);
		doAnswer(i -> {
			ChatValue chatValue = i.getArgument(0);
			chatValue.setState(State.DICT_ADD_CATEGORY);
			chatValue.setUser(ME);
			return null;
		}).when(userService).checkUser(any());
		Bot bot = new Bot(userService, mock(CommandChecker.class), mock(MenuService.class), Map.of(),
				mock(SuggestionHandler.class), handler, telegram);
		Update update = new Update();
		update.setCallbackQuery(query("shop:1:nothing"));

		bot.consume(update);

		ArgumentCaptor<AnswerCallbackQuery> answer = ArgumentCaptor.forClass(AnswerCallbackQuery.class);
		verify(telegram).execute(answer.capture());
		assertThat(answer.getValue().getCallbackQueryId()).isEqualTo("1");
		verify(telegram, never()).execute(any(SendMessage.class));
	}

	// лучше некрасивый список, чем никакого
	@Test
	void listRejectedByTelegramIsSentAsText() throws Exception {
		TelegramClient telegram = mock(TelegramClient.class);
		when(telegram.execute(any(SendRichMessage.class))).thenThrow(new TelegramApiRequestException("Error",
				ApiResponse.builder().ok(false).errorCode(400).errorDescription("Bad Request").build()));
		Update update = new Update();
		update.setCallbackQuery(query("shop:1:open"));

		bot(telegram).consume(update);

		ArgumentCaptor<SendMessage> sent = ArgumentCaptor.forClass(SendMessage.class);
		verify(telegram).execute(sent.capture());
		assertThat(sent.getValue().getText()).contains("куплено 0 из 4", "○ молоко\n○ сыр").doesNotContain("<");
	}

	@Test
	void telegramLibraryAcceptsMessages() throws Exception {
		SendRichMessage message = command().getRichMessage();
		message.validate();
		assertThat(JSON.writeValueAsString(message)).contains("\"rich_message\":{\"html\":");
		EditMessageText edit = press(open(), "○ молоко").getEditMessage();
		edit.validate();
		assertThat(JSON.writeValueAsString(edit)).contains("\"rich_message\":{\"html\":").doesNotContain("\"text\":null");
	}

	private Bot bot(TelegramClient telegram) {
		UserService userService = mock(UserService.class);
		doAnswer(i -> {
			i.<ChatValue>getArgument(0).setUser(ME);
			return null;
		}).when(userService).checkUser(any());
		return new Bot(userService, mock(CommandChecker.class), mock(MenuService.class), Map.of(),
				mock(SuggestionHandler.class), handler, telegram);
	}

	private void tap(Bot bot, String html, String button) {
		Update update = new Update();
		update.setCallbackQuery(received(data(html, button), html));
		bot.consume(update);
	}

	// так купленное выглядит в списке
	private static String bought(String name) {
		return "✅ " + name.chars().mapToObj(c -> (char) c + "\u0336").collect(Collectors.joining());
	}

	private ChatValue command() {
		Update update = new Update();
		update.setMessage(message("/shop"));
		ChatValue chatValue = new ChatValue(update);
		chatValue.setUser(ME);
		assertThat(ShopHandler.isShop(chatValue)).isTrue();
		handler.handle(chatValue);
		return chatValue;
	}

	private String open() {
		return command().getRichMessage().getRichMessage().getHtml();
	}

	private static String html(ChatValue chatValue) {
		return chatValue.getEditMessage().getRichMessage().getHtml();
	}

	private ChatValue press(String html, String button) {
		return handle(received(data(html, button), html), ME);
	}

	private String data(String html, String button) {
		return Stream.concat(BUTTON.matcher(html).results().map(b -> List.of(b.group(2), b.group(1))),
						service.listKeyboard(ME).getKeyboard().stream().flatMap(List::stream)
								.map(b -> List.of(b.getText(), b.getCallbackData())))
				.filter(b -> b.getFirst().equals(button)).findFirst().orElseThrow().getLast();
	}

	// нажатие проходит тот же путь, что и настоящее: JSON от Telegram, который разбирает библиотека.
	// если она не сможет прочитать список, бот перестанет получать сообщения вообще
	private static CallbackQuery received(String data, String html) {
		ObjectNode response = JSON.createObjectNode().put("ok", true);
		ObjectNode query = response.putArray("result").addObject().put("update_id", 1)
				.putObject("callback_query").put("id", "1").put("data", data).put("chat_instance", "1");
		query.putObject("from").put("id", 1).put("is_bot", false).put("first_name", "Я");
		ObjectNode message = query.putObject("message").put("message_id", 7).put("date", 1);
		message.putObject("chat").put("id", 5).put("type", "private");
		ArrayNode blocks = message.putObject("rich_message").putArray("blocks");
		Pattern.compile("<(h3|h4|p|footer|tg-button-row|hr)(?:/|[^>]*>(.*?)</\\1)>").matcher(html).results().forEach(m -> {
			ObjectNode block = blocks.addObject();
			switch (m.group(1)) {
				case "p" -> block.put("type", "paragraph").put("text", unescape(m.group(2)));
				case "hr" -> block.put("type", "divider");
				case "footer" -> block.put("type", "footer").put("text", unescape(m.group(2)));
				case "tg-button-row" -> {
					Matcher button = BUTTON.matcher(m.group(2));
					assertThat(button.find()).isTrue();
					block.put("type", "buttons").put("align", "left").putArray("buttons").addObject()
							.put("text", unescape(button.group(2))).put("style", "link").put("callback_data", button.group(1));
				}
				default -> block.put("type", "heading").put("text", unescape(m.group(2))).put("size", 4);
			}
		});
		try {
			return GetUpdates.builder().build().deserializeResponse(response.toString()).getFirst().getCallbackQuery();
		} catch (TelegramApiRequestException e) {
			throw new AssertionError(e);
		}
	}

	private static String unescape(String text) {
		return text.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
	}

	private ChatValue handle(CallbackQuery query, User user) {
		Update update = new Update();
		update.setCallbackQuery(query);
		ChatValue chatValue = new ChatValue(update);
		chatValue.setUser(user);
		handler.handle(chatValue);
		return chatValue;
	}

	private static CallbackQuery query(String data) {
		CallbackQuery query = new CallbackQuery();
		query.setId("1");
		query.setData(data);
		query.setMessage(message("список"));
		return query;
	}

	private static Message message(String text) {
		return Message.builder().messageId(7).text(text).chat(chat()).build();
	}

	private static Chat chat() {
		return Chat.builder().id(5L).type("private").build();
	}

	private static ProjectDto project(TaskResponse... tasks) {
		return new TodoistState(
				List.of(Project.builder().id("p").name("buylist").build()),
				List.of(Section.builder().id("s1").projectId("p").name("молочка").build()),
				List.of(tasks)).getBuyListProject().orElseThrow();
	}

	private static TaskResponse task(String id, String content, String sectionId) {
		return TaskResponse.builder().id(id).content(content).projectId("p").sectionId(sectionId).build();
	}
}
