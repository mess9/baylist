package org.baylist.tests.unit;

import org.baylist.api.TodoistFeignClient;
import org.baylist.db.entity.Category;
import org.baylist.db.entity.User;
import org.baylist.dto.todoist.api.Project;
import org.baylist.dto.todoist.api.Section;
import org.baylist.dto.todoist.api.TaskRequest;
import org.baylist.dto.todoist.api.TaskResponse;
import org.baylist.exception.TodoistApiException;
import org.baylist.service.DictionaryService;
import org.baylist.service.HistoryService;
import org.baylist.service.MarksBuffer;
import org.baylist.service.TaskService;
import org.baylist.service.TodoistService;
import org.baylist.service.UserService;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// без Spring и базы: перенос задачи в раздел не должен её терять
class MoveTasksToSectionTest {

	private static final String TOKEN = "Bearer test";
	private static final User USER = new User(1L, "test", null, "test", null, null, false);

	private final TodoistFeignClient api = api();
	private final TodoistService service = new TodoistService(api, mock(DictionaryService.class),
			mock(UserService.class), mock(HistoryService.class), mock(TaskService.class),
			mock(MarksBuffer.class));

	@Test
	void newTaskIsCreatedBeforeOldIsDeleted() {
		move();

		InOrder order = inOrder(api);
		order.verify(api).createTask(TOKEN, TaskRequest.builder().content("хлеб").projectId("p").sectionId("s").build());
		order.verify(api).deleteTask(TOKEN, "old");
	}

	@Test
	void oldTaskIsKeptWhenCreationFails() {
		when(api.createTask(any(), any())).thenThrow(new TodoistApiException("Неверный запрос"));

		assertThatThrownBy(this::move).isInstanceOf(TodoistApiException.class);

		verify(api, never()).deleteTask(any(), any());
	}

	private void move() {
		service.changeCategoryForExistTasks(TOKEN, new Category(1L, "еда", 1L), USER, List.of("хлеб"));
	}

	private static TodoistFeignClient api() {
		TodoistFeignClient api = mock(TodoistFeignClient.class);
		when(api.getProjects(TOKEN)).thenReturn(List.of(Project.builder().id("p").name("buylist").build()));
		when(api.getSectionsByProject(TOKEN, "p"))
				.thenReturn(List.of(Section.builder().id("s").projectId("p").name("еда").build()));
		when(api.getTasksByProject(eq(TOKEN), eq("p")))
				.thenReturn(List.of(TaskResponse.builder().id("old").content("хлеб").projectId("p").build()));
		return api;
	}
}
