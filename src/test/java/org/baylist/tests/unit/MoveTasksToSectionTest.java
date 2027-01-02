package org.baylist.tests.unit;

import org.baylist.api.TodoistFeignClient;
import org.baylist.api.TodoistSync;
import org.baylist.db.entity.Category;
import org.baylist.db.entity.User;
import org.baylist.dto.telegram.ChatValue;
import org.baylist.dto.todoist.api.Project;
import org.baylist.dto.todoist.api.Section;
import org.baylist.dto.todoist.api.SyncCommand;
import org.baylist.dto.todoist.api.TaskResponse;
import org.baylist.exception.TodoistApiException;
import org.baylist.service.DictionaryService;
import org.baylist.service.HistoryService;
import org.baylist.service.MarksBuffer;
import org.baylist.service.TaskService;
import org.baylist.service.TodoistService;
import org.baylist.service.UserService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// без Spring и базы: перенос задачи в раздел и очистка списка
class MoveTasksToSectionTest {

	private static final String TOKEN = "Bearer test";
	private static final User USER = new User(1L, "test", null, "test", null, null, false);

	private final TodoistFeignClient api = api();
	private final TodoistSync sync = mock(TodoistSync.class);
	private final TodoistService service = new TodoistService(api, sync, mock(DictionaryService.class),
			mock(UserService.class), mock(HistoryService.class), mock(TaskService.class),
			mock(MarksBuffer.class));

	// именно перенос: при создании заново терялись бы комментарии, срок и подзадачи
	@Test
	void taskIsMoved() {
		move("еда");

		List<SyncCommand> sent = sent();
		assertThat(sent).extracting(SyncCommand::type).containsExactly(SyncCommand.MOVE);
		assertThat(sent.getFirst().args()).isEqualTo(Map.of("id", "old", "section_id", "s"));
	}

	@Test
	void missingSectionIsCreatedInSameRequest() {
		move("выпечка");

		List<SyncCommand> sent = sent();
		assertThat(sent).extracting(SyncCommand::type).containsExactly(SyncCommand.ADD_SECTION, SyncCommand.MOVE);
		assertThat(sent.get(0).args()).isEqualTo(Map.of("name", "выпечка", "project_id", "p"));
		assertThat(sent.get(1).args()).containsEntry("section_id", sent.get(0).tempId());
	}

	// иначе словарик запомнит вариант, а задача останется без раздела
	@Test
	void rejectedMoveIsError() {
		when(sync.execute(any(), any())).thenAnswer(i -> i.getArgument(1));

		assertThatThrownBy(() -> move("еда")).isInstanceOf(TodoistApiException.class);
	}

	@Test
	void subtasksAreDeletedWithParent() {
		ChatValue chat = mock(ChatValue.class);
		when(chat.getUser()).thenReturn(USER);
		when(chat.getToken()).thenReturn(TOKEN);

		assertThat(service.clearBuyList(chat)).contains("изничтожен");

		assertThat(sent()).extracting(SyncCommand::type, SyncCommand::taskId)
				.containsExactly(org.assertj.core.groups.Tuple.tuple(SyncCommand.DELETE, "old"));
	}

	@Test
	void userIsToldWhenListIsNotCleared() {
		ChatValue chat = mock(ChatValue.class);
		when(chat.getUser()).thenReturn(USER);
		when(chat.getToken()).thenReturn(TOKEN);
		when(sync.execute(any(), any())).thenAnswer(i -> i.getArgument(1));

		assertThat(service.clearBuyList(chat)).contains("не дал удалить", ": 1.");
	}

	private void move(String category) {
		service.changeCategoryForExistTasks(TOKEN, new Category(1L, category, 1L), USER, List.of("хлеб"));
	}

	private List<SyncCommand> sent() {
		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<SyncCommand>> commands = ArgumentCaptor.forClass(List.class);
		verify(sync).execute(eq(TOKEN), commands.capture());
		return commands.getValue();
	}

	private static TodoistFeignClient api() {
		TodoistFeignClient api = mock(TodoistFeignClient.class);
		when(api.getProjects(TOKEN)).thenReturn(List.of(Project.builder().id("p").name("buylist").build()));
		when(api.getSectionsByProject(TOKEN, "p"))
				.thenReturn(List.of(Section.builder().id("s").projectId("p").name("еда").build()));
		when(api.getTasksByProject(eq(TOKEN), eq("p"))).thenReturn(List.of(
				TaskResponse.builder().id("old").content("хлеб").projectId("p").build(),
				TaskResponse.builder().id("sub").content("бородинский").projectId("p").parentId("old").build()));
		return api;
	}
}
