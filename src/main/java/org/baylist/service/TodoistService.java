package org.baylist.service;

import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import lombok.extern.slf4j.Slf4j;
import org.baylist.api.TodoistFeignClient;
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
import org.baylist.dto.todoist.api.TaskRequest;
import org.baylist.dto.todoist.api.TaskResponse;
import org.jetbrains.annotations.NotNull;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.baylist.dto.Constants.BUYLIST_PROJECT;
import static org.baylist.dto.Constants.UNKNOWN_CATEGORY;


@Service
@RequiredArgsConstructor
@Slf4j
@FieldDefaults(makeFinal = true, level = lombok.AccessLevel.PRIVATE)
public class TodoistService {

	TodoistFeignClient todoistApi;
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

	public void deleteTask(String token, TaskResponse task) {
		try {
			todoistApi.deleteTask(token, task.getId());
		} catch (Exception e) {
			log.warn("не удалось удалить задачу {} в Todoist: {}", task.getId(), e.getMessage());
		}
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
			ProjectDto project = buyListProject.get();
			project.getTasks().forEach(t -> todoistApi.deleteTask(chatValue.getToken(), t.getId()));
			syncBuyListData(chatValue.getUser());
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
			List<String> submittedTasks = submitToTodoist(chatValue.getUser(), recipient, buyListProjectDb, inputTasks);
			resultMessage(submittedTasks, chatValue, recipient);
			return inputTasks.getOrDefault(UNKNOWN_CATEGORY, Set.of()); // уже без тех, что были в Todoist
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

	@NotNull
	public List<String> submitToTodoist(User source, User recipient, Optional<ProjectDto> buyListProjectDb, Map<String, Set<String>> inputTasks) {
		if (buyListProjectDb.isPresent()) {
			String token = recipient.bearerToken();
			ProjectDto buylistProject = buyListProjectDb.get();
			String projectId = buylistProject.getProject().getId();
			List<TaskResponse> tasks = buylistProject.getTasks();
			List<SectionDto> sections = buylistProject.getSections();
			List<String> submittedTasks = new ArrayList<>();

			submittedTasks.addAll(sendTasksWithoutCategory(inputTasks, tasks, projectId, token));
			submittedTasks.addAll(sendTasksWithNotExistCategory(inputTasks, sections, projectId, token));
			submittedTasks.addAll(sendTasksWithExistCategory(inputTasks, sections, projectId, token));

			historyService.sendTasks(source, recipient, Action.SEND_TASK, submittedTasks.toString());
			return submittedTasks;
		} else {
			return List.of();
		}
	}

	public TaskResponse createTask(String token, TaskRequest task) {
		return todoistApi.createTask(token, task);
	}

	public void changeCategoryForExistTasks(String token, Category category, User user, List<String> addedVariants) {
		if (user.todoistToken() == null) return; // словарик можно вести и без Todoist
		ProjectDto buylistProject = getBuylistProjectDto(user);
		if (buylistProject.getProject() == null) return;
		List<TaskResponse> tasksWithoutSection = buylistProject.getTasksWithoutSection();
		Section section = buylistProject.getSections().stream()
				.map(SectionDto::getSection)
				.filter(s -> s.getName().equalsIgnoreCase(category.name()))
				.findAny().orElseGet(() -> createSection(token, Section.builder()
						.name(category.name())
						.projectId(buylistProject.getProject().getId())
						.build()));

		moveTasksToSection(token, addedVariants, section, tasksWithoutSection);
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


	public void sendOneTasksToTodoist(String token, TaskRequest task) {
		todoistApi.createTask(token, task);
	}

	//private
	private void moveTasksToSection(String token, List<String> addedVariants, Section c, List<TaskResponse> tasksWithoutSection) {
		tasksWithoutSection.stream()
				.filter(t -> addedVariants.stream().anyMatch(v -> v.equalsIgnoreCase(t.getContent())))
				.forEach(t -> {
					// сначала создаём, потом удаляем: если Todoist откажет, старая задача останется на месте
					sendOneTasksToTodoist(token,
							TaskRequest.builder()
									.content(t.getContent())
									.projectId(t.getProjectId())
									.sectionId(c.getId())
									.build());
					deleteTask(token, t);
				});
	}

	private Set<String> sendTasksWithoutCategory(Map<String, Set<String>> inputTasks,
	                                             List<TaskResponse> tasks,
	                                             String projectId,
	                                             String token) {
		Set<String> unknownSectionInputTask = inputTasks.get(UNKNOWN_CATEGORY);
		if (unknownSectionInputTask != null && !unknownSectionInputTask.isEmpty()) {
			removeExistingTasks(unknownSectionInputTask, tasks);
			sendTasks(unknownSectionInputTask, projectId, token);
			return unknownSectionInputTask;
		} else {
			return Set.of();
		}
	}

	private static void removeExistingTasks(Set<String> inputTasks, List<TaskResponse> existTasks) {
		inputTasks.removeIf(input -> existTasks.stream()
				.anyMatch(t -> input.equalsIgnoreCase(t.getContent())));
	}

	private Set<String> sendTasksWithExistCategory(Map<String, Set<String>> inputTasks,
	                                               List<SectionDto> sections,
	                                               String projectId,
	                                               String token) {
		Set<String> submittedTasks = new HashSet<>();
		inputTasks.forEach((category, inputTaskSet) -> {
			// задачи без категории уже отправлены в sendTasksWithoutCategory
			if (category.equals(UNKNOWN_CATEGORY)) return;

			List<SectionDto> matched = sections.stream()
					.filter(s -> s.getSection().getName().equalsIgnoreCase(category))
					.toList();
			if (matched.isEmpty()) return;

			matched.forEach(s -> removeExistingTasks(inputTaskSet, s.getTasks()));
			sendTasks(inputTaskSet, matched.getFirst().getSection(), projectId, token);
			submittedTasks.addAll(inputTaskSet);
		});
		return submittedTasks;
	}

	private void sendTasks(Set<String> taskList, String buyListProjectId, String token) {
		taskList.stream()
				.filter(t -> t != null && !t.isBlank())
				.map(String::trim)
				.forEach(t -> createTask(token, TaskRequest.builder()
						.content(t)
						.projectId(buyListProjectId)
						.build()));
	}

	private Set<String> sendTasksWithNotExistCategory(Map<String, Set<String>> inputTasks,
	                                                  List<SectionDto> sections,
	                                                  String projectId,
	                                                  String token) {
		List<Section> createdSections = getNotExistSections(inputTasks, sections).stream()
				.map(s -> sendSection(s, projectId, token)).toList();
		Set<String> submittedTasks = new HashSet<>();
		createdSections.forEach(s -> {
			Set<String> tasksForSection = new HashSet<>(inputTasks.get(s.getName()));
			sendTasks(tasksForSection, s, projectId, token);
			submittedTasks.addAll(tasksForSection);
		});
		return submittedTasks;
	}

	private void sendTasks(Set<String> taskList, Section section, String buyListProjectId, String token) {
		taskList.stream()
				.filter(t -> t != null && !t.isBlank())
				.map(String::trim)
				.forEach(t -> createTask(token, TaskRequest.builder()
						.content(t)
						.sectionId(section.getId())
						.projectId(buyListProjectId)
						.build()));
	}

	private void resultMessage(List<String> submittedTasks, ChatValue chatValue, User recipient) {
		InlineKeyboardMarkup keyboard = InlineKeyboardMarkup.builder()
				.keyboard(List.of(new InlineKeyboardRow(List.of(
						InlineKeyboardButton.builder()
								.text("показать полный список")
								.callbackData(Callbacks.VIEW.getCallbackData())
								.build())),
						new InlineKeyboardRow(ShopService.openButton(recipient.userId()))))
				.build();
		StringBuilder sb = new StringBuilder();
		if (!submittedTasks.isEmpty()) {
			sb.append("были добавлены следующие задачи\n"); //todo добавить вывод тех которы не были добавлены(дубликаты)
			submittedTasks.forEach(t -> sb.append(" - ").append(t).append("\n"));
		} else {
			sb.append("задачи не были добавлены, т.к. они уже присутствуют в существующем списке");
		}
		chatValue.setReplyText(sb.toString());
		chatValue.setReplyKeyboard(keyboard);
	}

	private List<String> getNotExistSections(Map<String, Set<String>> inputTasks, List<SectionDto> sections) {
		return inputTasks.keySet().stream()
				.filter(is -> !is.equals(UNKNOWN_CATEGORY))
				.filter(is -> sections.stream().noneMatch(s -> s.getSection().getName().equalsIgnoreCase(is)))
				.toList();
	}

	private Section sendSection(String sectionInput, String buyListProjectId, String token) {
		return createSection(token, Section.builder()
				.name(sectionInput)
				.projectId(buyListProjectId)
				.build());
	}

}
