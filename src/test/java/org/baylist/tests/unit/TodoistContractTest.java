package org.baylist.tests.unit;

import org.baylist.api.TodoistFeignClient;
import org.baylist.dto.todoist.api.Label;
import org.baylist.dto.todoist.api.Project;
import org.baylist.dto.todoist.api.Section;
import org.baylist.dto.todoist.api.TaskRequest;
import org.baylist.dto.todoist.api.TaskResponse;
import org.baylist.dto.todoist.api.TodoistPage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.baylist.util.convert.ToJson.getObjectMapper;

/**
 * Сверяет клиент и модели с контрактом Todoist. По умолчанию берёт сохранённую копию, чтобы сборка не зависела от сети.
 * Проверить, не сломал ли Todoist что-нибудь сейчас:
 * mvn test -Dtest=TodoistContractTest -Dtodoist.contract=https://developer.todoist.com/openapi.json
 * /sync в контракте нет, его ответ проверяют TodoistSyncTest и MarksBufferTest.
 */
class TodoistContractTest {

	private static final JsonMapper JSON = getObjectMapper();
	private static final JsonNode CONTRACT = contract();

	static Stream<Method> methods() {
		return Arrays.stream(TodoistFeignClient.class.getDeclaredMethods())
				.filter(m -> AnnotatedElementUtils.hasAnnotation(m, RequestMapping.class))
				.filter(m -> !m.getName().equals("sync"));
	}

	@ParameterizedTest
	@MethodSource("methods")
	void methodMatchesContract(Method method) {
		JsonNode operation = operation(method);
		assertThat(operation.path("deprecated").asBoolean(false)).as("метод устарел").isFalse();

		Set<String> allowed = operation.path("parameters").valueStream()
				.filter(p -> p.get("in").asString().equals("query"))
				.map(p -> p.get("name").asString()).collect(Collectors.toSet());
		for (Parameter parameter : method.getParameters()) {
			RequestParam query = parameter.getAnnotation(RequestParam.class);
			if (query != null) {
				assertThat(allowed).contains(query.value().isEmpty() ? parameter.getName() : query.value());
			}
			if (parameter.isAnnotationPresent(RequestBody.class)) {
				JsonNode schema = operation.at("/requestBody/content/application~1json/schema");
				Set<String> sent = sentFields(parameter.getType(), method.getName().startsWith("update"));
				schemas(schema).forEach(s -> assertKnown(s, sent));
			}
		}
		if (method.getReturnType() != void.class) {
			schemas(response(operation)).forEach(s -> {
				JsonNode body = s;
				if (method.getReturnType() == TodoistPage.class) {
					assertThat(names(s)).contains("results", "next_cursor");
					body = s.at("/properties/results/items");
				}
				Class<?> model = model(method);
				schemas(body).forEach(b -> assertKnown(b, fields(model)));
			});
		}
	}

	// ответ собран из примеров контракта, плюс поле, о котором бот ещё не знает
	@Test
	void contractExampleIsParsed() {
		JsonNode schema = schemas(response(operation(methodNamed("getTasksPage")))).getFirst();
		ObjectNode task = JSON.createObjectNode();
		schemas(schema.at("/properties/results/items")).getFirst().get("properties")
				.forEachEntry((name, property) -> task.set(name, property.at("/examples/0")));
		task.put("new_field", "x").putObject("due").put("date", "завтра").put("is_recurring", "как-нибудь");
		ObjectNode page = JSON.createObjectNode();
		page.put("new_field", 1).putArray("results").add(task);
		page.put("next_cursor", "c");

		TodoistPage<TaskResponse> parsed = JSON.readValue(page.toString(),
				JSON.getTypeFactory().constructParametricType(TodoistPage.class, TaskResponse.class));

		TaskResponse result = parsed.getResults().getFirst();
		assertThat(parsed.getNextCursor()).isEqualTo("c");
		assertThat(result.getId()).isEqualTo(task.get("id").asString()).isNotBlank();
		assertThat(result.getContent()).isEqualTo(task.get("content").asString()).isNotBlank();
		assertThat(result.getProjectId()).isNotBlank();
		assertThat(result.getSectionId()).isNotBlank();
		assertThat(result.getOrder()).isEqualTo(task.get("child_order").asInt());
		assertThat(result.isCompleted()).isEqualTo(task.get("checked").asBoolean());
		assertThat(JSON.readValue("{\"checked\":true}", TaskResponse.class).isCompleted()).isTrue();
	}

	private static Method methodNamed(String name) {
		return methods().filter(m -> m.getName().equals(name)).findFirst().orElseThrow();
	}

	private static JsonNode operation(Method method) {
		RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
		String path = "/api/v1/" + mapping.path()[0].replaceFirst("^/", "");
		String shape = path.replaceAll("\\{\\w+}", "{}");
		String verb = mapping.method()[0].name().toLowerCase();
		List<JsonNode> found = new ArrayList<>();
		CONTRACT.get("paths").forEachEntry((p, operations) -> {
			if (p.replaceAll("\\{\\w+}", "{}").equals(shape) && operations.has(verb)) found.add(operations.get(verb));
		});
		assertThat(found).as(verb + " " + path + " есть в контракте").hasSize(1);
		return found.getFirst();
	}

	private static JsonNode response(JsonNode operation) {
		return operation.at("/responses/200/content/application~1json/schema");
	}

	private static Class<?> model(Method method) {
		JavaType type = JSON.getTypeFactory().constructType(method.getGenericReturnType());
		return type.containedTypeCount() > 0 ? type.containedType(0).getRawClass() : type.getRawClass();
	}

	// что бот реально отправляет: все поля, которые умеет заполнять при создании или изменении
	private static Set<String> sentFields(Class<?> type, boolean update) {
		Object body;
		if (type == TaskRequest.class) {
			TaskRequest.TaskRequestBuilder task = TaskRequest.builder().content("c").description("d")
					.labels(List.of("l")).priority(1).due_datetime("d");
			body = update ? task.build() : task.projectId("p").sectionId("s").parentId("t").order(1).build();
		} else if (type == Section.class) {
			body = update ? Section.builder().name("n").build() : Section.builder().name("n").projectId("p").build();
		} else if (type == Project.class) {
			Project.ProjectBuilder project = Project.builder().name("n").description("d").color("red");
			body = update ? project.build() : project.parentId("p").build();
		} else {
			throw new AssertionError("неизвестное тело запроса " + type);
		}
		return Set.copyOf(JSON.valueToTree(body).propertyNames());
	}

	private static Set<String> fields(Class<?> model) {
		assertThat(model).isIn(Project.class, Section.class, TaskResponse.class, Label.class);
		Set<String> fields = new TreeSet<>();
		for (var field : model.getDeclaredFields()) {
			var name = field.getAnnotation(com.fasterxml.jackson.annotation.JsonProperty.class);
			fields.add(name == null ? field.getName() : name.value());
		}
		return fields;
	}

	private static void assertKnown(JsonNode schema, Set<String> used) {
		assertThat(names(schema)).containsAll(used);
		assertThat(used).filteredOn(name -> isDeprecated(schema.get("properties").get(name))).as("устаревшие поля").isEmpty();
	}

	// Todoist помечает устаревшие поля то признаком, то словом в описании
	private static boolean isDeprecated(JsonNode property) {
		return property.path("deprecated").asBoolean(false)
				|| property.path("description").asString("").toLowerCase().contains("deprecated");
	}

	private static Set<String> names(JsonNode schema) {
		return Set.copyOf(schema.get("properties").propertyNames());
	}

	// раскрывает ссылки и варианты: модель обязана подходить к каждому
	private static List<JsonNode> schemas(JsonNode schema) {
		if (schema.has("$ref")) {
			String name = schema.get("$ref").asString().replaceFirst(".*/", "");
			return schemas(CONTRACT.at("/components/schemas").get(name));
		}
		for (String union : List.of("anyOf", "oneOf")) {
			if (schema.has(union)) return schema.get(union).valueStream().flatMap(s -> schemas(s).stream()).toList();
		}
		assertThat(schema.has("properties")).as("схема с полями: " + schema).isTrue();
		return List.of(schema);
	}

	private static JsonNode contract() {
		String url = System.getProperty("todoist.contract");
		try (InputStream contract = url == null
				? TodoistContractTest.class.getResourceAsStream("/todoist/openapi.json")
				: URI.create(url).toURL().openStream()) {
			return JSON.readTree(contract);
		} catch (java.io.IOException e) {
			throw new IllegalStateException("не удалось прочитать контракт Todoist", e);
		}
	}
}
