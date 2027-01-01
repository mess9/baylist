package org.baylist.tests.unit;

import org.baylist.api.TodoistFeignClient;
import org.baylist.db.entity.Category;
import org.baylist.db.entity.Dialog;
import org.baylist.db.entity.User;
import org.baylist.db.entity.Variant;
import org.baylist.db.repo.CategoryRepository;
import org.baylist.db.repo.FriendsDao;
import org.baylist.db.repo.UserRepository;
import org.baylist.db.repo.VariantRepository;
import org.baylist.dto.telegram.Callbacks;
import org.baylist.dto.telegram.Commands;
import org.baylist.dto.telegram.State;
import org.baylist.dto.todoist.api.Project;
import org.baylist.dto.todoist.api.Section;
import org.baylist.dto.todoist.api.TaskResponse;
import org.baylist.service.CommonResponseService;
import org.baylist.service.DialogService;
import org.baylist.service.DictionaryService;
import org.baylist.service.HistoryService;
import org.baylist.service.MarksBuffer;
import org.baylist.service.MenuService;
import org.baylist.service.ShopService;
import org.baylist.service.TaskService;
import org.baylist.service.TgButtonService;
import org.baylist.service.TodoistService;
import org.baylist.service.UserService;
import org.baylist.service.suggestion.SuggestionService;
import org.baylist.telegram.Bot;
import org.baylist.telegram.handler.ClearHandler;
import org.baylist.telegram.handler.DefaultHandler;
import org.baylist.telegram.handler.ErrorHandler;
import org.baylist.telegram.handler.FriendsHandler;
import org.baylist.telegram.handler.HelpHandler;
import org.baylist.telegram.handler.MainMenuHandler;
import org.baylist.telegram.handler.ShopHandler;
import org.baylist.telegram.handler.StartHandler;
import org.baylist.telegram.handler.SuggestionHandler;
import org.baylist.telegram.handler.ViewHandler;
import org.baylist.telegram.handler.config.CommandChecker;
import org.baylist.telegram.handler.config.StateHandlerConfig;
import org.baylist.telegram.handler.dictionary.DictAddCategoryHandler;
import org.baylist.telegram.handler.dictionary.DictAddVariantToCategoryHandler;
import org.baylist.telegram.handler.dictionary.DictMenuHandler;
import org.baylist.telegram.handler.dictionary.DictRemoveCategoryHandler;
import org.baylist.telegram.handler.dictionary.DictRemoveVariantHandler;
import org.baylist.telegram.handler.dictionary.DictRenameCategoryHandler;
import org.baylist.telegram.handler.dictionary.DictViewHandler;
import org.baylist.telegram.handler.feedback.FeedbackAnswerHandler;
import org.baylist.telegram.handler.feedback.FeedbackRequestHandler;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationContext;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.send.SendRichMessage;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.ApiResponse;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.Contact;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.chat.Chat;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

// без Spring, базы и Todoist: что бы ни нажали и ни написали, бот должен ответить, иначе он выглядит зависшим
class BotNeverSilentTest {

	private static final User ME = new User(1L, "Я", null, "token", null, null, false);
	private static final User FRIEND = new User(2L, "Друг", null, "token2", null, null, false);
	private static final User NEWBIE = new User(1L, "Я", null, null, null, null, false);
	private static final Category CATEGORY = new Category(10L, "сыр & <ко>", 1L);

	@Test
	void everyButtonIsAnsweredInEveryState() {
		List<String> problems = new ArrayList<>();
		for (User me : List.of(ME, NEWBIE)) {
			for (State state : State.values()) {
				for (String data : buttons()) {
					check(new World(me, state), button(data), name(me) + state + " + кнопка " + data, problems);
				}
			}
		}
		assertThat(problems).isEmpty();
	}

	@Test
	void everyMessageIsAnsweredInEveryState() {
		List<String> problems = new ArrayList<>();
		for (User me : List.of(ME, NEWBIE)) {
			for (State state : State.values()) {
				Stream.concat(Arrays.stream(Commands.values()).map(Commands::getCommand),
						Stream.of("хлеб", "x", "сыр <b", "/unknown", "a".repeat(40))).forEach(text ->
						check(new World(me, state), text(text), name(me) + state + " + текст " + text, problems));
				check(new World(me, state), text(null), name(me) + state + " + стикер", problems);
				check(new World(me, state), contact(2L), name(me) + state + " + контакт", problems);
				check(new World(me, state), contact(null), name(me) + state + " + контакт без telegram", problems);
			}
		}
		assertThat(problems).isEmpty();
	}

	// как на самом деле нажимают: вход в меню, выбор категории, дальше ввод или "назад"
	@Test
	void dictionaryScenariosAreAnswered() {
		List<String> problems = new ArrayList<>();
		for (Callbacks start : List.of(Callbacks.DICT_VIEW, Callbacks.DICT_ADD_TASKS_TO_CATEGORY,
				Callbacks.DICT_RENAME_CATEGORY, Callbacks.DICT_REMOVE_CATEGORY, Callbacks.DICT_REMOVE_VARIANT)) {
			for (Update last : List.of(text("чеддер"), text(null), button("empty"), button("category:10"),
					button(Callbacks.DICT_SETTINGS.getCallbackData()), button(Callbacks.REMOVE_CATEGORY.getCallbackData()))) {
				World world = new World(ME, State.DICT_SETTING);
				String name = start + " -> категория -> " + (last.hasMessage() ? last.getMessage().getText() : last.getCallbackQuery().getData());
				check(world, button(start.getCallbackData()), name + " (1)", problems);
				world.state = switch (start) {
					case DICT_VIEW -> State.DICT_VIEW;
					case DICT_ADD_TASKS_TO_CATEGORY -> State.DICT_ADD_TASK_TO_CATEGORY;
					case DICT_RENAME_CATEGORY -> State.DICT_RENAME_CATEGORY;
					case DICT_REMOVE_CATEGORY -> State.DICT_REMOVE_CATEGORY;
					default -> State.DICT_REMOVE_VARIANT;
				};
				check(world, button("category:10"), name + " (2)", problems);
				check(world, last, name + " (3)", problems);
			}
		}
		assertThat(problems).isEmpty();
	}

	// так было при выкладке: класс не дочитался из перезаписанного jar
	@Test
	void brokenClassLoadingIsReported() {
		World world = new World(ME, State.DEFAULT);
		when(world.users.friendMe(anyLong())).thenThrow(new NoClassDefFoundError("DictMenuHandler$1"));

		world.bot.consume(text("хлеб"));

		assertThat(world.sentTexts()).singleElement().asString().contains("что-то сломалось");
	}

	@Test
	void messageRejectedByTelegramIsResentWithoutMarkup() {
		World world = new World(ME, State.DEFAULT);
		world.rejectHtml = true;

		world.bot.consume(button(Callbacks.VIEW_TASK_TO.getCallbackData() + "1"));

		assertThat(world.sentTexts()).last().asString().contains("молоко <3%").doesNotContain("<b>");
	}

	private static void check(World world, Update update, String name, List<String> problems) {
		world.sent.clear();
		try {
			world.bot.consume(update);
		} catch (Throwable e) {
			problems.add(name + ": " + e);
			return;
		}
		boolean silentButton = update.hasCallbackQuery()
				&& List.of("empty", "dictViewPaginationBack", "dictViewPaginationForward").contains(update.getCallbackQuery().getData());
		List<String> texts = world.sentTexts();
		if (texts.isEmpty() && !silentButton) problems.add(name + ": молчит");
		if (texts.stream().anyMatch(t -> t.contains("что-то сломалось"))) problems.add(name + ": ошибка");
		if (update.hasMessage() && world.sent.stream().anyMatch(EditMessageText.class::isInstance)) {
			problems.add(name + ": правит чужое сообщение");
		}
		for (Object sent : world.sent) {
			String html = sent instanceof SendMessage m && m.getParseMode() != null ? m.getText()
					: sent instanceof EditMessageText e && e.getParseMode() != null ? e.getText() : "";
			if (html.replaceAll("</?(b|i|u|s|code|a)( href=\"[^\"<>]*\")?>", "").matches("(?s).*<.*")) problems.add(name + ": битая разметка");
		}
	}

	private static List<String> buttons() {
		return Stream.concat(Arrays.stream(Callbacks.values()).map(c -> switch (c) {
			case SEND_TASK_TO, VIEW_TASK_TO -> c.getCallbackData() + "1";
			case CATEGORY_CHOICE -> c.getCallbackData() + "10";
			case FRIEND_REMOVE_MY_CHOICE, FRIEND_REMOVE_FROM_CHOICE -> c.getCallbackData() + ":2";
			case SUGGESTION -> c.getCallbackData() + "abc:0:yes";
			case SHOP -> c.getCallbackData() + "1:open";
			default -> c.getCallbackData();
		}), Stream.of("кнопка из старой версии")).toList();
	}

	private static String name(User me) {
		return me == ME ? "" : "[без токена] ";
	}

	private static Update text(String text) {
		return message(text, null);
	}

	private static Update contact(Long userId) {
		return message(null, new Contact("+1", "Друг", null, userId, null));
	}

	private static Update message(String text, Contact contact) {
		Update update = new Update();
		update.setMessage(Message.builder().messageId(1).text(text).contact(contact).chat(chat()).from(from()).build());
		return update;
	}

	private static Update button(String data) {
		CallbackQuery query = new CallbackQuery();
		query.setId("1");
		query.setData(data);
		query.setFrom(from());
		query.setMessage(Message.builder().messageId(1).text("меню").chat(chat()).build());
		Update update = new Update();
		update.setCallbackQuery(query);
		return update;
	}

	private static Chat chat() {
		return Chat.builder().id(1L).type("private").firstName("Я").build();
	}

	private static org.telegram.telegrambots.meta.api.objects.User from() {
		return org.telegram.telegrambots.meta.api.objects.User.builder().id(1L).firstName("Я").isBot(false).build();
	}

	// настоящие обработчики и сервисы, подменены только база, Todoist и Telegram
	private static class World {

		final List<Object> sent = new ArrayList<>();
		final UserRepository users = mock(UserRepository.class);
		final Bot bot;
		State state;
		boolean rejectHtml;

		World(User me, State state) {
			this.state = state;
			DialogService dialogs = mock(DialogService.class);
			when(dialogs.getState(anyLong())).thenAnswer(i -> this.state);
			when(dialogs.getDialog(anyLong())).thenAnswer(i -> new Dialog(1L, 1L, 1L, this.state));
			when(users.findByUserId(anyLong())).thenAnswer(i -> i.<Long>getArgument(0) == 1L ? me : FRIEND);
			when(users.friendMe(anyLong())).thenAnswer(i -> new ArrayList<>(me == ME ? List.of(FRIEND) : List.of()));
			when(users.friendsOf(anyLong())).thenAnswer(i -> new ArrayList<>(me == ME ? List.of(FRIEND) : List.of()));

			CategoryRepository categories = mock(CategoryRepository.class);
			when(categories.findByUserId(anyLong())).thenReturn(List.of(CATEGORY));
			VariantRepository variants = mock(VariantRepository.class);
			when(variants.findAllByCategoryId(anyLong())).thenReturn(List.of(new Variant(1L, "сыр <b", 10L)));

			TodoistFeignClient api = mock(TodoistFeignClient.class);
			when(api.getProjects(anyString())).thenReturn(me == ME ? List.of(project()) : List.of());
			when(api.getSectionsByProject(anyString(), anyString())).thenReturn(List.of());
			when(api.getTasksByProject(anyString(), anyString())).thenReturn(List.of(task()));
			when(api.createSection(anyString(), any())).thenAnswer(i -> i.<Section>getArgument(1));

			MenuService menu = new MenuService();
			MarksBuffer marksBuffer = mock(MarksBuffer.class);
			HistoryService history = mock(HistoryService.class);
			UserService userService = new UserService(users, dialogs, mock(FriendsDao.class), history);
			ApplicationContext context = mock(ApplicationContext.class);
			TodoistService[] todoistRef = new TodoistService[1];
			TodoistService lazyTodoist = mock(TodoistService.class, i -> i.getMethod().invoke(todoistRef[0], i.getArguments()));
			DictionaryService dictionary = new DictionaryService(context, categories, variants, menu, history,
					mock(CacheManager.class), lazyTodoist);
			when(context.getBean(DictionaryService.class)).thenReturn(dictionary);
			TodoistService todoist = new TodoistService(api, dictionary, userService, history, mock(TaskService.class),
					marksBuffer);
			todoistRef[0] = todoist;

			CommonResponseService responses = new CommonResponseService(todoist, userService, dictionary, menu);
			TgButtonService tgButtons = new TgButtonService(dictionary);
			SuggestionService suggestions = mock(SuggestionService.class);
			DictViewHandler view = new DictViewHandler(responses, dictionary, variants, menu);
			bot = new Bot(userService, new CommandChecker(), menu,
					new StateHandlerConfig().stateHandlers(
							new StartHandler(userService, responses), new ErrorHandler(),
							new DefaultHandler(todoist, menu, responses, userService, suggestions),
							new ClearHandler(todoist, responses, userService), new ViewHandler(responses),
							new FeedbackRequestHandler(), new FeedbackAnswerHandler(userService),
							new DictMenuHandler(responses, tgButtons, menu),
							new DictAddCategoryHandler(dictionary, responses, menu),
							new DictAddVariantToCategoryHandler(dictionary, responses, menu), view,
							new DictRemoveCategoryHandler(dictionary, responses, tgButtons, menu),
							new DictRenameCategoryHandler(dictionary, menu),
							new DictRemoveVariantHandler(dictionary, responses, view, menu),
							new MainMenuHandler(menu, userService, responses),
							new FriendsHandler(responses, userService, menu), new HelpHandler(menu, responses)),
					new SuggestionHandler(suggestions, todoist),
					new ShopHandler(new ShopService(todoist, marksBuffer), todoist),
					mock(TelegramClient.class, this::telegram));
		}

		private Object telegram(org.mockito.invocation.InvocationOnMock call) throws Throwable {
			if (!call.getMethod().getName().equals("execute")) return Mockito.RETURNS_DEFAULTS.answer(call);
			Object method = call.getArgument(0);
			if (rejectHtml && (method instanceof SendMessage m && m.getParseMode() != null
					|| method instanceof EditMessageText e && e.getParseMode() != null)) {
				throw new TelegramApiRequestException("Error", ApiResponse.builder().ok(false).errorCode(400)
						.errorDescription("Bad Request: can't parse entities").build());
			}
			sent.add(method);
			return null;
		}

		List<String> sentTexts() {
			return sent.stream().map(s -> switch (s) {
				case SendMessage m -> m.getText();
				case SendRichMessage m -> m.getRichMessage().getHtml();
				case EditMessageText e -> e.getRichMessage() == null ? e.getText() : e.getRichMessage().getHtml();
				case AnswerCallbackQuery a -> a.getText();
				default -> null;
			}).filter(t -> t != null && !t.isBlank()).toList();
		}

		private static Project project() {
			return Project.builder().id("p").name("buylist").build();
		}

		private static TaskResponse task() {
			return TaskResponse.builder().id("t").projectId("p").content("молоко <3%").build();
		}
	}

}
