package org.baylist.tests.unit;

import org.baylist.api.TodoistFeignClient;
import org.baylist.api.TodoistSync;
import org.baylist.db.entity.Category;
import org.baylist.db.entity.User;
import org.baylist.db.entity.Variant;
import org.baylist.db.repo.CategoryRepository;
import org.baylist.db.repo.VariantRepository;
import org.baylist.dto.todoist.TodoistState;
import org.baylist.dto.todoist.api.Project;
import org.baylist.dto.todoist.api.Section;
import org.baylist.dto.todoist.api.SyncCommand;
import org.baylist.dto.todoist.api.TaskResponse;
import org.baylist.service.DictionaryService;
import org.baylist.service.HistoryService;
import org.baylist.service.MarksBuffer;
import org.baylist.service.MenuService;
import org.baylist.service.TaskService;
import org.baylist.service.TodoistService;
import org.baylist.service.UserService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationContext;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// без Spring и базы: регистр не важен ни в списке задач, ни в словаре
class CaseInsensitiveTasksTest {

	private static final User USER = new User(1L, "test", null, "test", null, null, false);
	private static final Category FOOD = new Category(1L, "еда", 1L);

	private final ApplicationContext context = mock(ApplicationContext.class);
	private final CategoryRepository categories = mock(CategoryRepository.class);
	private final VariantRepository variants = mock(VariantRepository.class);
	private final TodoistSync sync = mock(TodoistSync.class);
	private final DictionaryService dictionary = new DictionaryService(context, categories, variants,
			mock(MenuService.class), mock(HistoryService.class), mock(CacheManager.class), mock(TodoistService.class));
	private final TodoistService todoist = new TodoistService(mock(TodoistFeignClient.class), sync, dictionary,
			mock(UserService.class), mock(HistoryService.class), mock(TaskService.class),
			mock(MarksBuffer.class));

	CaseInsensitiveTasksTest() {
		when(context.getBean(DictionaryService.class)).thenReturn(dictionary);
		when(categories.findByUserId(1L)).thenReturn(List.of(FOOD));
		when(variants.findAllByCategoryId(1L)).thenReturn(List.of(
				new Variant(1L, "хлеб", 1L), new Variant(2L, "молоко", 1L)));
		when(variants.findAllVariantsByUserId(1L)).thenReturn(List.of("хлеб", "молоко"));
	}

	@Test
	void tasksAreInLowerCaseWithoutDuplicates() {
		Map<String, Set<String>> parsed = dictionary.parseInputWithDict(
				List.of("Молоко", "МОЛОКО", "молоко", "Гвозди", "гвозди"), 1L);

		assertThat(parsed.get("еда")).containsExactly("молоко");
		assertThat(parsed.get("other")).containsExactly("гвозди");
	}

	@Test
	void existingTasksAreNotAddedAgain() {
		assertThat(submit("ХЛЕБ", "Молоко", "ГВОЗДИ", "Клей").added()).containsExactlyInAnyOrder("молоко", "клей");

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<SyncCommand>> sent = ArgumentCaptor.forClass(List.class);
		verify(sync).execute(any(), sent.capture());
		assertThat(sent.getValue()).extracting(SyncCommand::type).containsOnly(SyncCommand.ADD_TASK);
		assertThat(sent.getValue()).extracting(SyncCommand::args).containsExactlyInAnyOrder(
				Map.of("content", "молоко", "project_id", "p", "section_id", "s"),
				Map.of("content", "клей", "project_id", "p"));
	}

	// отклонённое не выдаём за добавленное и не отправляем на подбор категории
	@Test
	void rejectedTasksAreReportedSeparately() {
		when(sync.execute(any(), any())).thenAnswer(i -> i.<List<SyncCommand>>getArgument(1).stream()
				.filter(c -> "клей".equals(c.args().get("content"))).toList());

		TodoistService.Submitted submitted = submit("клей", "лампа", "молоко");

		assertThat(submitted.added()).containsExactlyInAnyOrder("лампа", "молоко");
		assertThat(submitted.rejected()).containsExactly("клей");
		assertThat(submitted.withoutCategory()).containsExactly("лампа");
	}

	@Test
	void variantsAreStoredInLowerCaseWithoutDuplicates() {
		assertThat(dictionary.addVariantsToCategory(List.of("ХЛЕБ", "Сыр", "сыр"), FOOD)).containsExactly("сыр");
	}

	@Test
	void variantIsRemovedInAnyCase() {
		assertThat(dictionary.removeVariants(List.of("Хлеб"), FOOD)).containsExactly("хлеб");
	}

	@Test
	void categoryIsNotRenamedToExistingOne() {
		Category other = new Category(2L, "дом", 1L);
		when(categories.findByUserId(1L)).thenReturn(List.of(FOOD, other));

		assertThat(dictionary.renameCategory(other, "Еда")).isFalse();
		assertThat(dictionary.renameCategory(other, "Дача")).isTrue();
		verify(categories).save(new Category(2L, "дача", 1L));
	}

	// в Todoist раздел "Еда" с задачей "Хлеб" и задача "гвозди" без раздела
	private TodoistService.Submitted submit(String... input) {
		TodoistState state = new TodoistState(
				List.of(Project.builder().id("p").name("buylist").build()),
				List.of(Section.builder().id("s").projectId("p").name("Еда").build()),
				List.of(TaskResponse.builder().id("1").content("Хлеб").projectId("p").sectionId("s").build(),
						TaskResponse.builder().id("2").content("гвозди").projectId("p").build()));
		return todoist.submitToTodoist(USER, USER, state.getBuyListProject().orElseThrow(),
				dictionary.parseInputWithDict(List.of(input), 1L));
	}
}
