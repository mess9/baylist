package org.baylist.dto.telegram;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Список покупок в том виде, в каком он показан в чате.
 *
 * @param notice приписка под списком, null - если её нет
 */
public record ShopList(List<Group> groups, String notice) {

	public ShopList mark(String taskId, boolean bought) {
		return new ShopList(groups.stream()
				.map(g -> new Group(g.name(), g.items().stream()
						.map(i -> i.taskId().equals(taskId) ? new Item(taskId, i.name(), bought) : i)
						.toList()))
				.toList(), notice);
	}

	/**
	 * @return только то, что ещё не куплено
	 */
	public ShopList left() {
		return new ShopList(groups.stream()
				.map(g -> new Group(g.name(), g.items().stream().filter(i -> !i.bought()).toList()))
				.filter(g -> !g.items().isEmpty())
				.toList(), notice);
	}

	public long total() {
		return items().count();
	}

	public long bought() {
		return items().filter(Item::bought).count();
	}

	public Optional<Item> find(String taskId) {
		return items().filter(i -> i.taskId().equals(taskId)).findAny();
	}

	private Stream<Item> items() {
		return groups.stream().flatMap(g -> g.items().stream());
	}

	public record Group(String name, List<Item> items) {
	}

	public record Item(String taskId, String name, boolean bought) {
	}

}
