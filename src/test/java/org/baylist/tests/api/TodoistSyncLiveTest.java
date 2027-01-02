package org.baylist.tests.api;

import org.baylist.api.TodoistFeignClient;
import org.baylist.api.TodoistSync;
import org.baylist.config.ApiClientConfig;
import org.baylist.db.entity.Category;
import org.baylist.db.entity.User;
import org.baylist.dto.telegram.ChatValue;
import org.baylist.dto.todoist.ProjectDto;
import org.baylist.dto.todoist.TodoistState;
import org.baylist.dto.todoist.api.Project;
import org.baylist.dto.todoist.api.Section;
import org.baylist.dto.todoist.api.SyncCommand;
import org.baylist.dto.todoist.api.TaskRequest;
import org.baylist.dto.todoist.api.TaskResponse;
import org.baylist.service.DictionaryService;
import org.baylist.service.HistoryService;
import org.baylist.service.MarksBuffer;
import org.baylist.service.TaskService;
import org.baylist.service.TodoistService;
import org.baylist.service.UserService;
import org.baylist.util.convert.ToJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.openfeign.FeignAutoConfiguration;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Весь путь задач через настоящий Todoist: добавить, изменить, отметить, удалить.
 * Работает во временном проекте: сервису он выдаётся за buylist, настоящий список не затрагивается.
 * База и Telegram не нужны, запускается только при заданной переменной TODOIST_TOKEN.
 */
@EnabledIfEnvironmentVariable(named = "TODOIST_TOKEN", matches = ".+")
class TodoistSyncLiveTest {

	private final String token = "Bearer " + System.getenv("TODOIST_TOKEN");
	private TodoistFeignClient api;
	private TodoistSync sync;

	@Test
	void tasksAreAddedChangedAndDeleted() {
		new ApplicationContextRunner()
				.withConfiguration(AutoConfigurations.of(FeignAutoConfiguration.class,
						HttpMessageConvertersAutoConfiguration.class, JacksonAutoConfiguration.class))
				.withUserConfiguration(ApiClientConfig.class)
				.withBean(JsonMapper.class, ToJson::getObjectMapper)
				.withBean(TodoistSync.class)
				.withPropertyValues("todoist.baseUrl=https://api.todoist.com/api/v1")
				.run(context -> {
					assertThat(context).hasNotFailed();
					api = context.getBean(TodoistFeignClient.class);
					sync = context.getBean(TodoistSync.class);
					inTemporaryProject();
				});
	}

	private void inTemporaryProject() {
		String projectId = api.createProject(token, Project.builder().name("baylist-sync-test").build()).getId();
		try {
			checkTasks(projectId);
		} finally {
			api.deleteProject(token, projectId);
		}
		assertThat(api.getProjects(token)).extracting(Project::getId).doesNotContain(projectId);
	}

	private void checkTasks(String projectId) {
		Project buylist = Project.builder().id(projectId).name("buylist").build();
		TodoistFeignClient onlyTestProject = mock(TodoistFeignClient.class, delegatesTo(api));
		doReturn(List.of(buylist)).when(onlyTestProject).getProjects(token);
		TodoistService service = new TodoistService(onlyTestProject, sync, mock(DictionaryService.class),
				mock(UserService.class), mock(HistoryService.class), mock(TaskService.class), mock(MarksBuffer.class));
		User user = new User(1L, "test", null, token.substring("Bearer ".length()), null, null, false);

		// добавление: пять задач и новый раздел одним запросом
		ProjectDto empty = new TodoistState(List.of(buylist), List.of(), List.of()).getBuyListProject().orElseThrow();
		TodoistService.Submitted submitted = service.submitToTodoist(user, user, empty, Map.of(
				"еда", Set.of("хлеб", "молоко"), "other", Set.of("клей", "гвозди", "лампа")));
		assertThat(submitted.rejected()).isEmpty();
		assertThat(submitted.added()).containsExactlyInAnyOrder("хлеб", "молоко", "клей", "гвозди", "лампа");
		Map<String, TaskResponse> added = tasks(projectId);
		assertThat(added).containsOnlyKeys("хлеб", "молоко", "клей", "гвозди", "лампа");
		assertThat(sections(projectId)).containsOnlyKeys("еда");
		assertThat(added.get("хлеб").getSectionId()).isEqualTo(sections(projectId).get("еда").getId());
		assertThat(added.get("клей").getSectionId()).isNull();

		// перенос в новый раздел: задача остаётся той же самой
		service.changeCategoryForExistTasks(token, new Category(1L, "дом", 1L), user, List.of("клей"));
		TaskResponse moved = tasks(projectId).get("клей");
		assertThat(moved.getId()).isEqualTo(added.get("клей").getId());
		assertThat(moved.getSectionId()).isEqualTo(sections(projectId).get("дом").getId());

		// изменение текста
		api.updateTask(token, added.get("лампа").getId(), TaskRequest.builder().content("лампочка").build());
		assertThat(tasks(projectId).get("лампочка").getId()).isEqualTo(added.get("лампа").getId());

		// галочка поставлена и снята
		String bread = added.get("хлеб").getId();
		assertThat(sync.execute(token, List.of(SyncCommand.forTask(SyncCommand.CLOSE, bread)))).isEmpty();
		assertThat(tasks(projectId)).doesNotContainKey("хлеб");
		assertThat(sync.execute(token, List.of(SyncCommand.forTask(SyncCommand.REOPEN, bread)))).isEmpty();
		assertThat(tasks(projectId)).containsKey("хлеб");

		// ошибка одной команды не мешает соседней, повтор с тем же uuid ничего не меняет
		SyncCommand delete = SyncCommand.forTask(SyncCommand.DELETE, added.get("гвозди").getId());
		SyncCommand wrong = SyncCommand.moveTask(added.get("молоко").getId(), "нет-такого-раздела");
		assertThat(sync.execute(token, List.of(wrong, delete))).containsExactly(wrong);
		assertThat(sync.execute(token, List.of(delete))).isEmpty();
		assertThat(tasks(projectId)).containsOnlyKeys("хлеб", "молоко", "клей", "лампочка");

		// очистка списка
		ChatValue chat = mock(ChatValue.class);
		when(chat.getUser()).thenReturn(user);
		when(chat.getToken()).thenReturn(token);
		assertThat(service.clearBuyList(chat)).contains("изничтожен");
		assertThat(tasks(projectId)).isEmpty();
	}

	private Map<String, TaskResponse> tasks(String projectId) {
		return api.getTasksByProject(token, projectId).stream()
				.collect(Collectors.toMap(TaskResponse::getContent, Function.identity()));
	}

	private Map<String, Section> sections(String projectId) {
		return api.getSectionsByProject(token, projectId).stream()
				.collect(Collectors.toMap(Section::getName, Function.identity()));
	}
}
