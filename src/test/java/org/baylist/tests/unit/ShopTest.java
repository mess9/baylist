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
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.chat.Chat;
import org.telegram.telegrambots.meta.api.objects.message.InaccessibleMessage;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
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
		ChatValue chatValue = command();

		assertThat(chatValue.getMessage().getText()).contains("куплено 0 из 4");
		assertThat(rows(open())).containsExactly(
				List.of("— без категории —"), List.of("⬜ батарейки"),
				List.of("— молочка —"), List.of("⬜ молоко", "⬜ сыр"), List.of("⬜ корм для кошки с индейкой"),
				List.of("🔄 обновить", "🏁 готово"));
	}

	@Test
	void tapMarksTaskAndSecondTapReturnsIt() {
		EditMessageText bought = press(open(), "⬜ молоко").getEditMessage();
		verify(buffer).add(ME, "t2", true, 5L);
		assertThat(bought.getText()).contains("куплено 1 из 4");

		EditMessageText returned = press(bought.getReplyMarkup(), "✅ молоко").getEditMessage();
		verify(buffer).add(ME, "t2", false, 5L);
		assertThat(returned.getText()).contains("куплено 0 из 4");
		assertThat(texts(returned.getReplyMarkup())).contains("⬜ молоко");
	}

	// вместе со вторым нажатием пришла клавиатура, где первой галочки ещё нет
	@Test
	void fastTapsDoNotLoseMarks() {
		InlineKeyboardMarkup stale = open();
		press(stale, "⬜ молоко");
		EditMessageText edit = press(stale, "⬜ сыр").getEditMessage();

		assertThat(edit.getText()).contains("куплено 2 из 4");
		assertThat(texts(edit.getReplyMarkup())).contains("✅ молоко", "✅ сыр");
	}

	@Test
	void marksSurviveRestart() {
		InlineKeyboardMarkup markup = press(open(), "⬜ молоко").getEditMessage().getReplyMarkup();
		handler = new ShopHandler(service, todoist);

		assertThat(press(markup, "⬜ сыр").getEditMessage().getText()).contains("куплено 2 из 4");
	}

	@Test
	void todoistErrorOnRefreshIsReported() {
		InlineKeyboardMarkup markup = open();
		when(todoist.getBuylistProjectDto(any())).thenThrow(new TodoistApiException("нет"));
		ChatValue chatValue = press(markup, "🔄 обновить");

		assertThat(chatValue.getEditMessage()).isNull();
		assertThat(chatValue.getCallbackAnswer()).contains("Todoist не выполнил запрос");
	}

	@Test
	void finishShowsWhatIsLeft() {
		InlineKeyboardMarkup markup = press(open(), "⬜ молоко").getEditMessage().getReplyMarkup();
		EditMessageText finish = press(markup, "🏁 готово").getEditMessage();

		assertThat(finish.getText()).contains("куплено 1 из 4", "осталось:", " - сыр").doesNotContain("молоко");
		assertThat(finish.getReplyMarkup()).isNull();
		verify(buffer).sendSoon(ME);
	}

	@Test
	void refreshTakesListFromTodoist() {
		InlineKeyboardMarkup markup = open();
		when(todoist.getBuylistProjectDto(any())).thenReturn(project(task("t9", "хлеб", null)));

		assertThat(texts(press(markup, "🔄 обновить").getEditMessage().getReplyMarkup()))
				.contains("⬜ хлеб").doesNotContain("⬜ молоко");
	}

	@Test
	void oldMessageWithoutContentIsReloaded() {
		CallbackQuery query = query("shop:1:buy:t2");
		query.setMessage(InaccessibleMessage.builder().chat(chat()).messageId(7).date(0).build());

		ChatValue chatValue = handle(query, ME);

		verify(buffer).add(ME, "t2", true, 5L);
		assertThat(chatValue.getEditMessage().getText()).contains("куплено 0 из 4");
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
		InlineKeyboardMarkup owners = open();
		assertThat(texts(owners)).containsExactly("Друг", "Я");

		ChatValue friendList = press(owners, "Друг");
		assertThat(friendList.getMessage().getText()).contains("список покупок: Друг");
		press((InlineKeyboardMarkup) friendList.getMessage().getReplyMarkup(), "⬜ молоко");
		verify(buffer).add(FRIEND, "t2", true, 5L);
	}

	@Test
	void hugeListFitsTelegramLimits() {
		when(todoist.getBuylistProjectDto(any())).thenReturn(project(IntStream.range(0, 150)
				.mapToObj(i -> task("6X7rM8997g3RQmvh", "я".repeat(200), i % 2 == 0 ? "s1" : null))
				.toArray(TaskResponse[]::new)));
		List<InlineKeyboardButton> buttons = buttons(open());

		assertThat(buttons).hasSizeLessThanOrEqualTo(100)
				.allMatch(b -> b.getCallbackData().getBytes().length <= 64)
				.anyMatch(b -> b.getText().startsWith("ещё "));
	}

	@Test
	void emptyAndMissingProject() {
		when(todoist.getBuylistProjectDto(any())).thenReturn(project());
		assertThat(command().getMessage().getText()).contains("открытых задач нет");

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

	private ChatValue command() {
		Update update = new Update();
		update.setMessage(message("/shop", null));
		ChatValue chatValue = new ChatValue(update);
		chatValue.setUser(ME);
		assertThat(ShopHandler.isShop(chatValue)).isTrue();
		handler.handle(chatValue);
		return chatValue;
	}

	private InlineKeyboardMarkup open() {
		return (InlineKeyboardMarkup) command().getMessage().getReplyMarkup();
	}

	private ChatValue press(InlineKeyboardMarkup markup, String button) {
		CallbackQuery query = query(buttons(markup).stream()
				.filter(b -> b.getText().equals(button)).findAny().orElseThrow().getCallbackData());
		query.setMessage(message("список", markup));
		return handle(query, ME);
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
		query.setMessage(message("список", null));
		return query;
	}

	private static Message message(String text, InlineKeyboardMarkup markup) {
		return Message.builder().messageId(7).text(text).chat(chat()).replyMarkup(markup).build();
	}

	private static Chat chat() {
		return Chat.builder().id(5L).type("private").build();
	}

	private static List<List<String>> rows(InlineKeyboardMarkup markup) {
		return markup.getKeyboard().stream()
				.map(r -> r.stream().map(InlineKeyboardButton::getText).toList()).toList();
	}

	private static List<InlineKeyboardButton> buttons(InlineKeyboardMarkup markup) {
		return markup.getKeyboard().stream().flatMap(List::stream).toList();
	}

	private static List<String> texts(InlineKeyboardMarkup markup) {
		return buttons(markup).stream().map(InlineKeyboardButton::getText).toList();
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
