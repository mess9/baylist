package org.baylist.service;

import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import lombok.extern.slf4j.Slf4j;
import org.baylist.api.TodoistFeignClient;
import org.baylist.api.TodoistSync;
import org.baylist.db.entity.Category;
import org.baylist.db.entity.User;
import org.baylist.dto.telegram.Action;
import org.baylist.dto.telegram.Callbacks;
import org.baylist.dto.telegram.ChatValue;
import org.baylist.dto.todoist.ProjectDto;
import org.baylist.dto.todoist.SectionDto;
import org.baylist.dto.todoist.TodoistState;
import org.baylist.dto.todoist.api.Project;
import org.baylist.dto.todoist.api.Section;
import org.baylist.dto.todoist.api.SyncCommand;
import org.baylist.dto.todoist.api.TaskRequest;
import org.baylist.dto.todoist.api.TaskResponse;
import org.baylist.exception.TodoistApiException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static org.baylist.dto.Constants.BUYLIST_PROJECT;
import static org.baylist.dto.Constants.UNKNOWN_CATEGORY;


@Service
@RequiredArgsConstructor
@Slf4j
@FieldDefaults(makeFinal = true, level = lombok.AccessLevel.PRIVATE)
public class TodoistService {

	TodoistFeignClient todoistApi;
	TodoistSync todoistSync;
	DictionaryService dictionaryService;
	Map<Long, TodoistState> todoistStateMap = new ConcurrentHashMap<>();
	UserService userService;
	HistoryService historyService;
	TaskService taskService;
	MarksBuffer marksBuffer;

	public Project createProject(String token, Project project) {
		return todoistApi.createProject(token, project);
	}

	public Section createSection(String token, Section section) {
		return todoistApi.createSection(token, section);
	}

	public void createProject(ChatValue chatValue) {
		String token = chatValue.getToken();
		if (todoistApi.getProjects(token).stream().noneMatch(p -> p.getName().equalsIgnoreCase(BUYLIST_PROJECT))) {
			createProject(token, Project.builder()
					.name(BUYLIST_PROJECT)
					.build());
		}
	}

	public String clearBuyList(ChatValue chatValue) {
		syncBuyListData(chatValue.getUser());
		Optional<ProjectDto> buyListProject = findBuylistProject(chatValue.getUser());
		if (buyListProject.isPresent()) {
			List<TaskResponse> tasks = buyListProject.get().getTasks();
			Set<String> ids = tasks.stream().map(TaskResponse::getId).collect(Collectors.toSet());
			// подзадачи Todoist удаляет вместе с родителем, отдельная команда на них вернула бы ошибку
			List<SyncCommand> rejected = todoistSync.execute(chatValue.getToken(), tasks.stream()
					.filter(t -> t.getParentId() == null || !ids.contains(t.getParentId()))
					.map(t -> SyncCommand.forTask(SyncCommand.DELETE, t.getId()))
					.toList());
			syncBuyListData(chatValue.getUser());
			if (!rejected.isEmpty()) {
				return "Todoist не дал удалить часть задач: %d. Посмотреть, что осталось: /view".formatted(rejected.size());
			}
			return "список покупок беспощадно изничтожен";
		} else {
			return "проекта со списком покупок не существует, можно настроить тут /start";
		}
	}

	/**
	 * @return добавленные задачи, для которых в словарике получателя нет категории
	 */
	public Set<String> sendTasksToTodoist(ChatValue chatValue, User recipient, String input) {
		syncBuyListData(recipient);
		List<String> tasksInput = dictionaryService.splitInputTasks(input);
		Map<String, Set<String>> inputTasks = dictionaryService.parseInputWithDict(tasksInput, recipient.userId());
		Optional<ProjectDto> buyListProjectDb = findBuylistProject(recipient);

		if (buyListProjectDb.isPresent()) {
			Submitted submitted = submitToTodoist(chatValue.getUser(), recipient, buyListProjectDb.get(), inputTasks);
			resultMessage(submitted, chatValue, recipient);
			return submitted.withoutCategory();
		} else {
			chatValue.setReplyText("проект buylist в todoist не существует,\n" +
					"прошу проследовать в режим первоначальной настройки /start");
			return Set.of();
		}
	}

	public void syncBuyListData(User recipient) {
		marksBuffer.flush(recipient);
		log.info("request to todoist for get data by buylist project");
		List<Project> projects = todoistApi.getProjects(recipient.bearerToken());
		Optional<Project> buylistProject = projects
				.stream().filter(p -> p.getName().equalsIgnoreCase(BUYLIST_PROJECT))
				.findAny();
		if (buylistProject.isPresent()) {
			String projectId = buylistProject.get().getId();
			List<Section> todoistBuylistSections = todoistApi.getSectionsByProject(recipient.bearerToken(), projectId);
			List<TaskResponse> todoistBuylistTasks = todoistApi.getTasksByProject(recipient.bearerToken(), projectId);
			taskService.syncTasks(recipient, todoistBuylistSections, todoistBuylistTasks);
			todoistStateMap.put(recipient.userId(),
					new TodoistState(projects, todoistBuylistSections, todoistBuylistTasks));
		} else {
			todoistStateMap.remove(recipient.userId());
			log.error("buylist project not found");
		}
	}

	public String getBuylistProject(User recipient) {
		syncBuyListData(recipient);
		return findBuylistProject(recipient)
				.map(ProjectDto::toString)
				.orElse("проекта со списком покупок не существует, можно настроить тут /start");
	}

	@Transactional
	public List<User> checkRecipients(ChatValue chatValue) {
		User iUser = chatValue.getUser();
		boolean isExistToken = userService.isExistToken(iUser.userId());
		List<User> friendMe = userService.getFriendMe(iUser.userId());

		if (isExistToken) friendMe.add(iUser);
		return friendMe;
	}

	/**
	 * @param added           что появилось в Todoist
	 * @param rejected        что Todoist не принял
	 * @param withoutCategory добавленные задачи без категории
	 */
	public record Submitted(List<String> added, List<String> rejected, Set<String> withoutCategory) {
	}

	/**
	 * Добавляет задачи, которых ещё нет в проекте, и недостающие разделы для них.
	 */
	public Submitted submitToTodoist(User source, User recipient, ProjectDto buylistProject, Map<String, Set<String>> inputTasks) {
		String projectId = buylistProject.getProject().getId();
		List<SyncCommand> commands = new ArrayList<>();
		Map<String, SyncCommand> taskCommands = new LinkedHashMap<>();
		Set<String> withoutCategory = new LinkedHashSet<>();

		inputTasks.forEach((category, input) -> {
			boolean unknown = category.equals(UNKNOWN_CATEGORY);
			List<SectionDto> sections = unknown ? List.of() : buylistProject.getSections().stream()
					.filter(s -> s.getSection().getName().equalsIgnoreCase(category))
					.toList();
			List<TaskResponse> existing = unknown ? buylistProject.getTasks()
					: sections.stream().flatMap(s -> s.getTasks().stream()).toList();
			List<String> tasks = newTasks(input, existing);
			if (tasks.isEmpty()) return;

			String sectionId = null;
			if (!sections.isEmpty()) {
				sectionId = sections.getFirst().getSection().getId();
			} else if (!unknown) {
				SyncCommand section = SyncCommand.addSection(category, projectId);
				commands.add(section);
				sectionId = section.tempId();
			}
			for (String task : tasks) {
				SyncCommand command = SyncCommand.addTask(task, projectId, sectionId);
				commands.add(command);
				taskCommands.put(command.uuid(), command);
				if (unknown) withoutCategory.add(task);
			}
		});

		Set<String> rejectedIds = todoistSync.execute(recipient.bearerToken(), commands).stream()
				.map(SyncCommand::uuid)
				.collect(Collectors.toSet());
		List<String> added = new ArrayList<>();
		List<String> rejected = new ArrayList<>();
		taskCommands.forEach((uuid, command) ->
				(rejectedIds.contains(uuid) ? rejected : added).add(command.args().get("content")));
		rejected.forEach(withoutCategory::remove);

		historyService.sendTasks(source, recipient, Action.SEND_TASK, added.toString());
		return new Submitted(added, rejected, withoutCategory);
	}

	private static List<String> newTasks(Set<String> input, List<TaskResponse> existing) {
		return input.stream()
				.filter(t -> t != null && !t.isBlank())
				.map(String::trim)
				.filter(t -> existing.stream().noneMatch(e -> t.equalsIgnoreCase(e.getContent())))
				.toList();
	}

	public TaskResponse createTask(String token, TaskRequest task) {
		return todoistApi.createTask(token, task);
	}

	public void changeCategoryForExistTasks(String token, Category category, User user, List<String> addedVariants) {
		if (user.todoistToken() == null) return; // словарик можно вести и без Todoist
		ProjectDto buylistProject = getBuylistProjectDto(user);
		if (buylistProject.getProject() == null) return;
		List<SyncCommand> commands = new ArrayList<>();
		String sectionId = buylistProject.getSections().stream()
				.map(SectionDto::getSection)
				.filter(s -> s.getName().equalsIgnoreCase(category.name()))
				.map(Section::getId)
				.findAny().orElseGet(() -> {
					SyncCommand section = SyncCommand.addSection(category.name(), buylistProject.getProject().getId());
					commands.add(section);
					return section.tempId();
				});
		buylistProject.getTasksWithoutSection().stream()
				.filter(t -> addedVariants.stream().anyMatch(v -> v.equalsIgnoreCase(t.getContent())))
				.forEach(t -> commands.add(SyncCommand.moveTask(t.getId(), sectionId)));

		if (!todoistSync.execute(token, commands).isEmpty()) {
			throw new TodoistApiException("Не все задачи перенесены в раздел");
		}
	}

	public ProjectDto getBuylistProjectDto(User recipient) {
		syncBuyListData(recipient);
		return findBuylistProject(recipient).orElseGet(ProjectDto::new);
	}

	// если проекта в Todoist нет, то и состояния нет
	private Optional<ProjectDto> findBuylistProject(User user) {
		return Optional.ofNullable(todoistStateMap.get(user.userId()))
				.flatMap(TodoistState::getBuyListProject);
	}


	private void resultMessage(Submitted submitted, ChatValue chatValue, User recipient) {
		InlineKeyboardMarkup keyboard = InlineKeyboardMarkup.builder()
				.keyboard(List.of(new InlineKeyboardRow(List.of(
						InlineKeyboardButton.builder()
								.text("показать полный список")
								.callbackData(Callbacks.VIEW.getCallbackData())
								.build())),
						new InlineKeyboardRow(ShopService.openButton(recipient.userId()))))
				.build();
		StringBuilder sb = new StringBuilder();
		if (!submitted.added().isEmpty()) {
			sb.append("были добавлены следующие задачи\n"); //todo добавить вывод тех которы не были добавлены(дубликаты)
			submitted.added().forEach(t -> sb.append(" - ").append(t).append("\n"));
		} else if (submitted.rejected().isEmpty()) {
			sb.append("задачи не были добавлены, т.к. они уже присутствуют в существующем списке");
		}
		if (!submitted.rejected().isEmpty()) {
			sb.append("Todoist не принял задачи\n");
			submitted.rejected().forEach(t -> sb.append(" - ").append(t).append("\n"));
		}
		chatValue.setReplyText(sb.toString());
		chatValue.setReplyKeyboard(keyboard);
	}

}
