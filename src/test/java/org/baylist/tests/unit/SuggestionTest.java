package org.baylist.tests.unit;

import org.baylist.db.entity.Category;
import org.baylist.db.entity.User;
import org.baylist.db.repo.FriendsDao;
import org.baylist.db.repo.UserRepository;
import org.baylist.dto.telegram.ChatValue;
import org.baylist.dto.telegram.State;
import org.baylist.exception.TodoistApiException;
import org.baylist.service.CommonResponseService;
import org.baylist.service.DialogService;
import org.baylist.service.DictionaryService;
import org.baylist.service.HistoryService;
import org.baylist.service.MenuService;
import org.baylist.service.TgButtonService;
import org.baylist.service.TodoistService;
import org.baylist.service.UserService;
import org.baylist.service.suggestion.CategoryClassifier;
import org.baylist.service.suggestion.SuggestionService;
import org.baylist.telegram.Bot;
import org.baylist.telegram.handler.DefaultHandler;
import org.baylist.telegram.handler.SuggestionHandler;
import org.baylist.telegram.handler.config.CommandChecker;
import org.baylist.telegram.handler.dictionary.DictMenuHandler;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.chat.Chat;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

// без Spring, базы и модели: диалог подсказок в одном сообщении
class SuggestionTest {

	private static final User SENDER = new User(1L, "test", null, "token", null, null, true);
	private static final User FRIEND = new User(2L, "friend", null, "token2", null, null, true);
	private static final Category VEGETABLES = new Category(10L, "овощи", 2L);
	private static final Category PHARMACY = new Category(11L, "аптека", 2L);

	private final CategoryClassifier classifier = mock(CategoryClassifier.class);
	private final DictionaryService dictionary = mock(DictionaryService.class);
	private final TelegramClient telegram = mock(TelegramClient.class);
	private final TodoistService todoist = mock(TodoistService.class);
	private final SuggestionService service = new SuggestionService(classifier, dictionary, telegram);
	private final SuggestionHandler handler = new SuggestionHandler(service, todoist);

	SuggestionTest() {
		Map<String, List<String>> answer = new LinkedHashMap<>();
		answer.put("овощи", List.of("Репа", "клей"));
		answer.put("аптека", List.of("бинт"));
		when(classifier.isConfigured()).thenReturn(true);
		when(classifier.classify(any(), any())).thenReturn(answer);
		when(dictionary.getDict(2L)).thenReturn(Map.of("овощи", Set.of(), "аптека", Set.of()));
		when(dictionary.getCategoriesByUserIdNoCache(2L)).thenReturn(List.of(VEGETABLES, PHARMACY));
		when(dictionary.learnVariants(any(), any(), any())).thenAnswer(i -> i.getArgument(2));
		when(todoist.checkRecipients(any())).thenReturn(List.of(FRIEND));
	}

	@Test
	void categoriesAreAskedOneByOneInOneMessage() throws Exception {
		SendMessage first = suggest();
		assertThat(first.getText()).contains("1 из 2", "«овощи»");
		assertThat(buttons(first)).containsExactly("✅ Репа", "✅ клей", "да", "нет");

		EditMessageText withoutGlue = press(first, "✅ клей");
		assertThat(buttons(withoutGlue)).containsExactly("✅ Репа", "▫️ клей", "да", "нет");

		EditMessageText second = press(withoutGlue, "да");
		verify(dictionary).learnVariants(FRIEND, VEGETABLES, List.of("Репа"));
		assertThat(second.getText()).contains("2 из 2", "«аптека»");
		assertThat(buttons(second)).containsExactly("✅ бинт", "да", "нет");

		EditMessageText finish = press(second, "нет");
		verify(dictionary, never()).learnVariants(any(), eq(PHARMACY), any());
		assertThat(finish.getText()).contains("«овощи»: Репа").doesNotContain("аптека");
		assertThat(finish.getReplyMarkup()).isNull();
	}

	@Test
	void secondTapDoesNotAcceptNextCategory() throws Exception {
		SendMessage first = suggest();
		press(first, "да");
		EditMessageText afterDoubleTap = press(first, "да");

		verify(dictionary, times(1)).learnVariants(any(), any(), any());
		assertThat(afterDoubleTap.getText()).contains("2 из 2");
	}

	@Test
	void todoistErrorKeepsTheStep() throws Exception {
		when(dictionary.learnVariants(any(), eq(VEGETABLES), any())).thenThrow(new TodoistApiException("нет"));

		EditMessageText edit = press(suggest(), "да");

		assertThat(edit.getText()).contains("Todoist не ответил", "1 из 2");
		assertThat(buttons(edit)).contains("да");
	}

	@Test
	void formerFriendCannotChangeDictionary() throws Exception {
		SendMessage first = suggest();
		when(todoist.checkRecipients(any())).thenReturn(List.of(SENDER));

		press(first, "да");

		verify(dictionary, never()).learnVariants(any(), any(), any());
	}

	@Test
	void foreignOrLostDialogIsNotAvailable() throws Exception {
		String data = data(suggest().getReplyMarkup(), "да");
		ChatValue stranger = callback(data, new User(3L, "x", null, null, null, null, true));
		handler.handle(stranger);
		assertThat(stranger.getEditMessage().getText()).contains("устарела");

		ChatValue lost = callback("suggest:00000000:0:yes", SENDER);
		handler.handle(lost);
		assertThat(lost.getEditMessage().getText()).contains("устарела");
	}

	@Test
	void removedCategoryIsSkipped() throws Exception {
		SendMessage first = suggest();
		when(dictionary.getCategoriesByUserIdNoCache(2L)).thenReturn(List.of(PHARMACY));

		assertThat(press(first, "да").getText()).contains("2 из 2");
		verify(dictionary, never()).learnVariants(any(), any(), any());
	}

	@Test
	void modelFailureIsSilent() {
		when(classifier.classify(any(), any())).thenThrow(new RuntimeException("таймаут"));
		service.suggest(1L, SENDER, FRIEND, List.of("репа"));
		verifyNoInteractions(telegram);
	}

	@Test
	void longAndExtraTasksAreNotSentToModel() {
		List<String> tasks = new ArrayList<>(List.of("я".repeat(101)));
		for (int i = 0; i < 60; i++) tasks.add("задача " + i);

		service.suggest(1L, SENDER, FRIEND, tasks);

		verify(classifier).classify(eq(tasks.subList(1, 36)), any());
	}

	@Test
	void bothSidesHaveToAgree() {
		assertThat(service.isAllowed(SENDER, FRIEND)).isTrue();
		assertThat(service.isAllowed(SENDER.withSuggestCategories(false), FRIEND)).isFalse();
		assertThat(service.isAllowed(SENDER, FRIEND.withSuggestCategories(false))).isFalse();
		when(classifier.isConfigured()).thenReturn(false);
		assertThat(service.isAllowed(SENDER, FRIEND)).isFalse();
	}

	@Test
	void callbackDataFitsTelegramLimit() throws Exception {

		assertThat(data(suggest().getReplyMarkup(), "да").getBytes()).hasSizeLessThanOrEqualTo(64);
	}

	@Test
	void modelIsAskedOnlyAfterReplyAndOnlyWithConsent() throws Exception {
		SuggestionService suggestions = mock(SuggestionService.class);
		DefaultHandler defaultHandler = new DefaultHandler(todoist, mock(MenuService.class),
				mock(CommonResponseService.class), mock(UserService.class), suggestions);
		when(todoist.sendTasksToTodoist(any(), any(), any())).thenReturn(Set.of("репа"));
		Bot bot = bot(defaultHandler);

		bot.consume(message("репа"));
		verify(suggestions, never()).suggest(anyLong(), any(), any(), any());

		when(suggestions.isAllowed(SENDER, FRIEND)).thenReturn(true);
		bot.consume(message("репа"));
		InOrder order = inOrder(telegram, suggestions);
		order.verify(telegram, times(2)).execute(any(SendMessage.class));
		order.verify(suggestions).suggest(5L, SENDER, FRIEND, Set.of("репа"));
	}

	@Test
	void suggestionButtonsWorkInAnyState() throws Exception {
		SendMessage first = suggest();
		Bot bot = bot(chatValue -> {
			throw new AssertionError("кнопка подсказки не должна попасть в обработчик состояния");
		});

		bot.consume(callback(data(first.getReplyMarkup(), "нет"), SENDER).getUpdate());

		verify(telegram).execute(any(EditMessageText.class));
	}

	@Test
	void switchInDictionaryMenuChangesUserAndButton() {
		DictMenuHandler menu = new DictMenuHandler(mock(CommonResponseService.class),
				mock(TgButtonService.class), new MenuService());
		ChatValue on = callback("dictSuggestions", SENDER.withSuggestCategories(false));
		menu.handle(on);
		assertThat(on.getUser()).isEqualTo(SENDER);
		assertThat(on.getEditMessage().getText()).contains("включены", "стороннему сервису");
		assertThat(buttons(on.getEditMessage())).anyMatch(b -> b.contains("подсказки категорий: вкл"));

		ChatValue off = callback("dictSuggestions", SENDER);
		menu.handle(off);
		assertThat(off.getUser().suggestCategories()).isFalse();
		assertThat(buttons(off.getEditMessage())).anyMatch(b -> b.contains("подсказки категорий: выкл"));
	}

	// Bot в конце обработки сохраняет пользователя из chatValue
	@Test
	void savedTokenIsNotOverwrittenByOldUser() {
		UserRepository users = mock(UserRepository.class);
		User newcomer = new User(1L, "test", null, null, null, null, false);
		when(users.findByUserId(1L)).thenReturn(newcomer);
		UserService userService = new UserService(users, mock(DialogService.class), mock(FriendsDao.class), mock(HistoryService.class));
		ChatValue chatValue = new ChatValue(message("token"));
		chatValue.setUser(newcomer);

		userService.saveToken(chatValue, "new-token");

		assertThat(chatValue.getUser().todoistToken()).isEqualTo("new-token");
		assertThat(chatValue.getToken()).isEqualTo("Bearer new-token");
	}

	private Bot bot(org.baylist.telegram.handler.config.DialogHandler defaultHandler) {
		UserService userService = mock(UserService.class);
		doAnswer(i -> {
			ChatValue chatValue = i.getArgument(0);
			chatValue.setState(State.DEFAULT);
			chatValue.setUser(SENDER);
			return null;
		}).when(userService).checkUser(any());
		return new Bot(userService, mock(CommandChecker.class), mock(MenuService.class),
				Map.of(State.DEFAULT, defaultHandler), handler, telegram);
	}

	private SendMessage suggest() throws Exception {
		service.suggest(5L, SENDER, FRIEND, List.of("Репа", "клей", "бинт", "гвозди"));
		ArgumentCaptor<SendMessage> sent = ArgumentCaptor.forClass(SendMessage.class);
		verify(telegram, org.mockito.Mockito.atLeastOnce()).execute(sent.capture());
		return sent.getValue();
	}

	private EditMessageText press(SendMessage message, String button) {
		return press(data(message.getReplyMarkup(), button));
	}

	private EditMessageText press(EditMessageText message, String button) {
		return press(data(message.getReplyMarkup(), button));
	}

	private EditMessageText press(String data) {
		ChatValue chatValue = callback(data, SENDER);
		handler.handle(chatValue);
		return chatValue.getEditMessage();
	}

	private static List<String> buttons(SendMessage message) {
		return buttons(message.getReplyMarkup()).stream().map(InlineKeyboardButton::getText).toList();
	}

	private static List<String> buttons(EditMessageText message) {
		return buttons(message.getReplyMarkup()).stream().map(InlineKeyboardButton::getText).toList();
	}

	private static List<InlineKeyboardButton> buttons(Object markup) {
		return ((InlineKeyboardMarkup) markup).getKeyboard().stream().flatMap(List::stream).toList();
	}

	private static String data(Object markup, String button) {
		return buttons(markup).stream().filter(b -> b.getText().equals(button)).findAny().orElseThrow().getCallbackData();
	}

	private static ChatValue callback(String data, User user) {
		CallbackQuery query = new CallbackQuery();
		query.setData(data);
		query.setFrom(telegramUser());
		query.setMessage(message("").getMessage());
		Update update = new Update();
		update.setCallbackQuery(query);
		ChatValue chatValue = new ChatValue(update);
		chatValue.setUser(user);
		return chatValue;
	}

	private static Update message(String text) {
		Update update = new Update();
		update.setMessage(Message.builder().messageId(7).text(text)
				.chat(Chat.builder().id(5L).type("private").build())
				.from(telegramUser()).build());
		return update;
	}

	private static org.telegram.telegrambots.meta.api.objects.User telegramUser() {
		return org.telegram.telegrambots.meta.api.objects.User.builder().id(1L).firstName("test").isBot(false).build();
	}
}
