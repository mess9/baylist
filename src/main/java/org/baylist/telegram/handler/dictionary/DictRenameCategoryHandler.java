package org.baylist.telegram.handler.dictionary;

import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import org.baylist.db.entity.Category;
import org.baylist.dto.telegram.Callbacks;
import org.baylist.dto.telegram.ChatValue;
import org.baylist.dto.telegram.State;
import org.baylist.service.DictionaryService;
import org.baylist.service.MenuService;
import org.baylist.telegram.handler.config.DialogHandler;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.baylist.util.Util.escapeHtml;

@Component
@RequiredArgsConstructor
@FieldDefaults(makeFinal = true, level = lombok.AccessLevel.PRIVATE)
public class DictRenameCategoryHandler implements DialogHandler {

	DictionaryService dictionaryService;
	MenuService menuService;
	Map<Long, Category> selectedCategory = new ConcurrentHashMap<>();


	// state DICT_RENAME_CATEGORY
	@Override
	public void handle(ChatValue chatValue) {
		if (chatValue.isCallback()) {
			String callbackData = chatValue.getCallbackData();
			if (callbackData.equals(Callbacks.DICT_SETTINGS.getCallbackData())) {
				selectedCategory.remove(chatValue.getUserId());
				menuService.dictionaryMainMenu(chatValue, true);
			} else if (callbackData.startsWith(Callbacks.CATEGORY_CHOICE.getCallbackData())) {
				Long categoryId = Long.parseLong(callbackData.substring(Callbacks.CATEGORY_CHOICE.getCallbackData().length()));
				Long userId = chatValue.getUserId();
				var categoryDb = dictionaryService.getCategoryByCategoryIdAndUserId(categoryId, userId);
				selectedCategory.put(userId, categoryDb);
				chatValue.setEditText("прошу ввести новое название для категории - [ <b>" + escapeHtml(categoryDb.name()) + "</b> ]");
				chatValue.setEditReplyParseModeHtml();
				chatValue.setState(State.DICT_RENAME_CATEGORY);
			}
		} else {
			Long userId = chatValue.getUserId();
			var category = selectedCategory.get(userId);
			if (category != null) {
				String newCategoryName = chatValue.getInputText();
				if (validate(newCategoryName)) {
					boolean renamed = dictionaryService.renameCategory(category, newCategoryName);
					chatValue.setState(State.DICT_SETTING);
					selectedCategory.remove(userId);
					menuService.dictionaryMainMenu(chatValue, false);
					chatValue.setReplyText(renamed
							? "категория переименована"
							: "категория с таким названием уже существует");
				} else {
					chatValue.setReplyText("категория без названия - это очень философски, но в todoist такое не поймут.\nвведи хоть что-нибудь");
				}
			} else {
				menuService.dictionaryMainMenu(chatValue, false);
				chatValue.setReplyText("имя хорошее, но кому оно достанется?\nсначала выбери категорию кнопкой");
			}
		}
	}

	private boolean validate(String newCategoryName) {
		return newCategoryName != null && !newCategoryName.isBlank();
	}

}
