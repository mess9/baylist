package org.baylist.service.suggestion;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.experimental.FieldDefaults;

import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Подсказки по одному отправленному списку задач. Живут в одном сообщении: шаг - это одна категория.
 */
@Getter
@FieldDefaults(level = AccessLevel.PRIVATE)
public class SuggestionDialog {

	final String id = UUID.randomUUID().toString().substring(0, 8);
	final Instant created = Instant.now();
	final long userId;
	final long recipientId;
	final List<Step> steps;
	final Set<Integer> excluded = new HashSet<>();
	final Map<String, List<String>> accepted = new LinkedHashMap<>();
	int current;

	public SuggestionDialog(long userId, long recipientId, Map<String, List<String>> tasksByCategory) {
		this.userId = userId;
		this.recipientId = recipientId;
		this.steps = tasksByCategory.entrySet().stream()
				.map(e -> new Step(e.getKey(), List.copyOf(e.getValue())))
				.toList();
	}

	public boolean isFinished() {
		return current >= steps.size();
	}

	public Step step() {
		return steps.get(current);
	}

	public void toggle(int task) {
		if (!excluded.remove(task)) excluded.add(task);
	}

	public List<String> selectedTasks() {
		List<String> tasks = step().tasks();
		return tasks.stream().filter(t -> !excluded.contains(tasks.indexOf(t))).toList();
	}

	public void accept(List<String> added) {
		if (!added.isEmpty()) accepted.put(step().category(), added);
		next();
	}

	public void next() {
		excluded.clear();
		current++;
	}

	public record Step(String category, List<String> tasks) {
	}

}
