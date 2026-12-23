# Changelog

What changed in Konstruct for Android, for the people who use it. A version's section becomes the text of
its [release](https://github.com/konstruct-msg/construct-android/releases).

**Updating:** install the new APK over the old one. Do not uninstall the app first: your keys and chats are
stored on the phone and go with it.

**Обновление:** ставьте новый APK поверх старого. Не удаляйте приложение перед этим: ключи и переписка
хранятся на телефоне и пропадут вместе с ним.

## 0.43.0

**Why update:** you can find any message in your chats, and see at once where the new ones begin.

- Search in the chat list now looks through all your messages, not only the last one in each chat. Tap a result and the chat opens at that message.
- Search inside a chat covers all of it: the arrows take you from one match to the next, and the messages around it stay in place. Search runs on your phone; nothing is sent to the server.
- Dates stand between the messages, and the date stays at the top while you scroll.
- A chat with unread messages opens at the "New messages" line. If you are reading further up, the "down" button shows how many new messages have come.

**Зачем обновляться:** можно найти любое сообщение в переписке и сразу видно, где начинаются новые.

- Поиск в списке чатов теперь идёт по всем сообщениям, а не только по последнему в каждом чате. Нажмите на найденное, и чат откроется на этом сообщении.
- Поиск внутри чата охватывает его целиком: стрелки ведут от одного совпадения к другому, а сообщения вокруг остаются на месте. Поиск идёт на телефоне, на сервер ничего не отправляется.
- Между сообщениями стоят даты, и при прокрутке дата остаётся вверху.
- Чат с непрочитанными открывается на линии «Новые сообщения». Если вы читаете выше, кнопка «вниз» показывает, сколько пришло новых.

## 0.42.4

**Why update:** messages from someone you have been chatting with for a while no longer risk being lost, and GIFs play.

- GIFs and animated WebP pictures now move, and are sent whole. Before, only the first frame was sent, so ones sent earlier stay still. On Android 10 and older, animated WebP shows its first frame.
- After a message arrived late, the app could keep the chat going but, a week later, drop the keys it needed to read it. New messages from that person then disappeared without a trace. Fixed; chats affected less than a week ago repair themselves after the update.

**Зачем обновляться:** сообщения от человека, с которым вы давно переписываетесь, больше не рискуют потеряться, а гифки играют.

- Гифки и анимированные картинки WebP теперь двигаются и отправляются целиком. Раньше уходил только первый кадр, поэтому отправленные до обновления останутся неподвижными. На Android 10 и старше анимированный WebP показывает первый кадр.
- Если какое-то сообщение приходило с опозданием, приложение продолжало переписку, но через неделю могло удалить нужные для неё ключи. Новые сообщения от этого человека пропадали без следа. Исправлено; переписка, которую это задело меньше недели назад, восстановится сама после обновления.

## 0.42.3

**Why update:** first messages from new contacts no longer get lost if the connection drops while the app renews its keys.

- Once a week the app renews one of its keys. If the server's answer got lost, new contacts could not reach you until the next renewal. Now the app finishes it on the next try.

**Зачем обновляться:** первые сообщения от новых собеседников больше не теряются, если связь пропала, пока приложение меняло ключи.

- Раз в неделю приложение меняет один из своих ключей. Если ответ сервера терялся, новые собеседники не могли вам написать до следующей смены. Теперь приложение доводит её до конца при следующей попытке.

## 0.42.2

**Why update:** messages no longer stop arriving until you restart the app.

- A failed weekly key renewal could stop incoming messages until the app was started again. Fixed.
- When you send many messages in a row, the ones over the server's limit now wait and go out by themselves instead of being marked as not sent.

**Зачем обновляться:** сообщения больше не перестают приходить до перезапуска приложения.

- После сорвавшейся еженедельной смены ключа входящие могли не приходить, пока не перезапустишь приложение. Исправлено.
- Если отправить много сообщений подряд, лишние для сервера теперь ждут и уходят сами, а не помечаются неотправленными.

## 0.42.1

**Why update:** messages arrive again sooner after the connection silently dies.

- The app notices a dead connection earlier and does not close a working one too soon.

**Зачем обновляться:** сообщения быстрее начинают приходить снова, если связь незаметно оборвалась.

- Приложение раньше замечает мёртвое соединение и не закрывает исправное раньше времени.

## 0.42.0

**Why update:** a big step in how the app connects and delivers messages. After this version you cannot go back to an older one.

- With VEIL set to Auto, a blocked or silent route is left within seconds and the next one is tried at once.
- A message sent again after a lost answer no longer arrives twice.
- An incoming message is not lost if the app is closed before it has been saved.
- Photos, videos and files: after a failed upload the next try takes another route.
- A message of a kind your version does not know is shown as a note asking you to update, not dropped.

**Зачем обновляться:** большой шаг в том, как приложение подключается и доставляет сообщения. Вернуться с этой версии на старую нельзя.

- Когда VEIL в режиме «Авто», заблокированный или молчащий путь приложение оставляет за секунды и сразу пробует следующий.
- Сообщение, отправленное повторно после потерянного ответа, больше не приходит дважды.
- Входящее сообщение не теряется, если приложение закрыли раньше, чем оно сохранилось.
- Фото, видео и файлы: после неудачной отправки следующая попытка идёт другим путём.
- Сообщение незнакомого вида показывается строкой с просьбой обновиться, а не пропадает.

## 0.41.0

**Why update:** read marks reach all of a person's devices.

- Delivery and read marks, and your contact card, reach every device of the person you write to. A mark the server refused is sent again.
- Tap a sticker to open its pack.
- The screen stays on during a video call.

**Зачем обновляться:** отметки о прочтении доходят до всех устройств собеседника.

- Отметки о доставке и прочтении и ваша карточка контакта доходят до каждого устройства собеседника. Отклонённая сервером отметка отправляется снова.
- Нажатие на стикер открывает его набор.
- Экран не гаснет во время видеозвонка.
