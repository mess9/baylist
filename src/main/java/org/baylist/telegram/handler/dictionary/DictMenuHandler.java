package org.baylist.telegram.handler.dictionary;

import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import org.baylist.db.entity.User;
import org.baylist.dto.telegram.Callbacks;
import org.baylist.dto.telegram.ChatValue;
import org.baylist.dto.telegram.State;
import org.baylist.service.CommonResponseService;
import org.baylist.service.MenuService;
import org.baylist.service.TgButtonService;
import org.baylist.telegram.handler.config.DialogHandler;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@FieldDefaults(makeFinal = true, level = lombok.AccessLevel.PRIVATE)
public class DictMenuHandler implements DialogHandler {

	CommonResponseService responseService;
	TgButtonService tgButtonService;
	MenuService menuService;


	// state DICT_SETTING
	@Override
	public void handle(ChatValue chatValue) {
		if (chatValue.isCallback()) {
			Callbacks callback = Callbacks.fromValue(chatValue.getCallbackData());
			switch (callback) {
				case MAIN_MENU -> menuService.mainMenu(chatValue, true);
				case CANCEL -> responseService.cancelMessage(chatValue);
				case DICT_VIEW -> dictView(chatValue);
				case DICT_ADD_CATEGORY -> addCategory(chatValue);
				case DICT_ADD_TASKS_TO_CATEGORY -> addVariantsToCategory(chatValue);
				case DICT_REMOVE_CATEGORY -> removeCategory(chatValue);
				case DICT_RENAME_CATEGORY -> renameCategory(chatValue);
				case DICT_REMOVE_VARIANT -> removeVariants(chatValue);
				case DICT_SUGGESTIONS -> switchSuggestions(chatValue);
				case DICT_HELP -> responseService.dictHelp(chatValue);
				case DICT_SETTINGS -> menuService.dictionaryMainMenu(chatValue, true);
				default -> {
				} // кнопка из другого меню, ответит Bot
			}
		} else {
			menuService.dictionaryMainMenu(chatValue, false);
		}
	}

	private void dictView(ChatValue chatValue) {
		chatValue.setEditText("внутрь какой категории заглянуть?");
		tgButtonService.setCategoriesChoiceKeyboard(chatValue, State.DICT_VIEW, true);
	}

	private static void addCategory(ChatValue chatValue) {
		chatValue.setEditText("""
				<b>внимательно слушаю</b>
				 как ты назовёшь <u>новую категорию</u> задач<b>?</b>
				
				<code>- добавить варианты задач, в эту категорию можно будет после её создания</code>
				<code>- название категории должно быть в одну строчку</code>
				<code>- состоять из одного или нескольких слов</code>
				<code>- без спецсимволов</code>
				""");
		chatValue.setEditReplyParseModeHtml();
		chatValue.setState(State.DICT_ADD_CATEGORY);
	}

	private void addVariantsToCategory(ChatValue chatValue) {
		chatValue.setEditText("в какую именно категорию добавить варианты задач?");
		tgButtonService.setCategoriesChoiceKeyboard(chatValue, State.DICT_ADD_TASK_TO_CATEGORY, true);
	}

	private void removeCategory(ChatValue chatValue) {
		responseService.textChoiceRemoveCategory(chatValue);
		tgButtonService.setCategoriesChoiceKeyboard(chatValue, State.DICT_REMOVE_CATEGORY, true);
	}

	private void renameCategory(ChatValue chatValue) {
		chatValue.setEditText("какую категорию переименовать?");
		tgButtonService.setCategoriesChoiceKeyboard(chatValue, State.DICT_RENAME_CATEGORY, true);
	}

	private void switchSuggestions(ChatValue chatValue) {
		User user = chatValue.getUser();
		boolean enabled = !user.suggestCategories();
		chatValue.setUser(user.withSuggestCategories(enabled)); // в базу сохранит Bot
		menuService.dictionaryMainMenu(chatValue, true);
		chatValue.getEditMessage().setText(enabled ? """
				🤖 подсказки категорий включены
				
				если задачи нет в словарике, нейронка предложит для неё категорию, а ты решишь, добавлять или нет
				
				для этого такие задачи и примеры слов из словарика отправляются стороннему сервису. \
				когда задачи отправляет друг, подсказки работают, если они включены у вас обоих""" : """
				🤖 подсказки категорий выключены, нейронке больше ничего не отправляется""");
	}

	private void removeVariants(ChatValue chatValue) {
		chatValue.setEditText("выбери категорию, из которой удалить варианты задач");
		tgButtonService.setCategoriesChoiceKeyboard(chatValue, State.DICT_REMOVE_VARIANT, true);
	}


}
