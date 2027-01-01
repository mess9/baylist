package org.baylist.service.suggestion;

import lombok.AccessLevel;
import lombok.experimental.FieldDefaults;
import lombok.extern.slf4j.Slf4j;
import org.baylist.exception.AiException;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.openai.OpenAiChatModel.ResponseFormat;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Раскладывает незнакомые словарику задачи по уже существующим категориям с помощью языковой модели.
 * Модель только выбирает из списка: ни придумать категорию, ни что-то выполнить она не может.
 */
@Component
@Slf4j
@FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
public class CategoryClassifier {

	static final String DONT_KNOW = "не знаю";
	static final int EXAMPLES_IN_CATEGORY = 20; // похожих на задачи и столько же остальных
	private static final int MIN_WORD_LENGTH = 3;
	private static final int ROOT_LENGTH = 5;

	private static final JsonMapper JSON = JsonMapper.builder().build();
	private static final String INSTRUCTION = """
			Ты раскладываешь задачи и покупки по категориям личного словаря пользователя. \
			Примеры в категориях важнее общих представлений: у пользователя свои привычки и местные названия. \
			Если задача того же рода, что и примеры в категории, выбирай эту категорию, даже если такого слова среди примеров нет. \
			Если по смыслу не подходит ни одна категория или слово непонятно, отвечай "%s".

			Категории:
			%s

			В ответе должен быть ровно один элемент на каждую задачу, id - номер задачи, task - её текст без изменений.""";

	ChatClient chatClient;
	boolean configured;

	public CategoryClassifier(ChatClient.Builder chatClientBuilder,
	                          @Value("${spring.ai.openai.api-key:}") String apiKey) {
		this.chatClient = chatClientBuilder.build();
		this.configured = !apiKey.isBlank();
		if (!configured) {
			log.warn("не задан OPENAI_TOKEN, подсказок категорий не будет");
		}
	}

	public boolean isConfigured() {
		return configured;
	}

	/**
	 * @param dictionary категории с известными словами
	 * @return категория -> подходящие ей задачи; задач, для которых категория не нашлась, в ответе нет
	 */
	public Map<String, List<String>> classify(List<String> tasks, Map<String, Set<String>> dictionary) {
		if (tasks.isEmpty() || dictionary.isEmpty()) return Map.of();

		// готовые сообщения, а не шаблоны: фигурные скобки в задачах не должны ломать запрос
		String answer = chatClient.prompt()
				.messages(new SystemMessage(instruction(tasks, dictionary)), new UserMessage(numbered(tasks)))
				.options(OpenAiChatOptions.builder().responseFormat(ResponseFormat.builder()
						.jsonSchema(schema(dictionary.keySet()))
						.strict(true)
						.build()))
				.call()
				.content();
		if (answer == null || answer.isBlank()) throw new AiException("модель вернула пустой ответ");

		return group(tasks, dictionary.keySet(), JSON.readValue(answer, Answer.class));
	}

	private static Map<String, List<String>> group(List<String> tasks, Set<String> categories, Answer answer) {
		Map<Integer, String> categoryById = new LinkedHashMap<>();
		answer.items().stream()
				.filter(i -> i.isAbout(tasks))
				.forEach(i -> categoryById.putIfAbsent(i.id(), i.category()));

		Map<String, List<String>> result = new LinkedHashMap<>();
		for (int i = 0; i < tasks.size(); i++) {
			String category = categoryById.get(i);
			if (category != null && categories.contains(category)) {
				result.computeIfAbsent(category, c -> new ArrayList<>()).add(tasks.get(i));
			}
		}
		return result;
	}

	private static String instruction(List<String> tasks, Map<String, Set<String>> dictionary) {
		String categories = dictionary.entrySet().stream()
				.map(e -> "- " + e.getKey()
						+ (e.getValue().isEmpty() ? "" : ": " + String.join(", ", examples(e.getValue(), tasks))))
				.collect(Collectors.joining("\n"));
		return INSTRUCTION.formatted(DONT_KNOW, categories);
	}

	/**
	 * Сначала слова, похожие на сами задачи: "витамин д" подскажет, куда положить "витамины".
	 * Затем остальные, через равные промежутки по алфавиту: однокоренные стоят рядом, и примеры выходят разными.
	 */
	static List<String> examples(Collection<String> words, List<String> tasks) {
		Map<Boolean, List<String>> bySimilarity = words.stream().sorted()
				.collect(Collectors.partitioningBy(w -> tasks.stream().anyMatch(t -> isSimilar(w, t))));
		return Stream.of(bySimilarity.get(true), bySimilarity.get(false))
				.flatMap(CategoryClassifier::evenly)
				.toList();
	}

	private static Stream<String> evenly(List<String> words) {
		int count = Math.min(words.size(), EXAMPLES_IN_CATEGORY);
		return IntStream.range(0, count).mapToObj(i -> words.get(i * words.size() / count));
	}

	/**
	 * Похожи, если хотя бы одно слово начинается одинаково.
	 */
	private static boolean isSimilar(String a, String b) {
		return roots(a).anyMatch(root -> roots(b).anyMatch(root::equals));
	}

	private static Stream<String> roots(String text) {
		return Stream.of(text.toLowerCase().split("[^\\p{L}\\d]+"))
				.filter(w -> w.length() >= MIN_WORD_LENGTH)
				.map(w -> w.substring(0, Math.min(w.length(), ROOT_LENGTH)));
	}

	private static String numbered(List<String> tasks) {
		return IntStream.range(0, tasks.size())
				.mapToObj(i -> i + ". " + tasks.get(i))
				.collect(Collectors.joining("\n"));
	}

	private static String schema(Set<String> categories) {
		List<String> allowed = Stream.concat(categories.stream(), Stream.of(DONT_KNOW)).distinct().toList();
		// порядок полей важен: повторив номер и текст задачи до категории, модель не путает задачи местами
		Map<String, Object> fields = new LinkedHashMap<>();
		fields.put("id", Map.of("type", "integer"));
		fields.put("task", Map.of("type", "string"));
		fields.put("category", Map.of("type", "string", "enum", allowed));
		Map<String, Object> item = object(fields);
		return JSON.writeValueAsString(object(Map.of("items", Map.of("type", "array", "items", item))));
	}

	private static Map<String, Object> object(Map<String, Object> properties) {
		return Map.of(
				"type", "object",
				"additionalProperties", false,
				"required", List.copyOf(properties.keySet()),
				"properties", properties);
	}

	record Answer(List<Item> items) {
	}

	record Item(int id, String task, String category) {

		// если номер и текст не сходятся, ответ сбился, и такой подсказке верить нельзя
		boolean isAbout(List<String> tasks) {
			return id >= 0 && id < tasks.size() && task != null && tasks.get(id).strip().equalsIgnoreCase(task.strip());
		}

	}

}
