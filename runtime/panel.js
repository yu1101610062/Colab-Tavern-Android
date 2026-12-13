// Limited, in-memory adapter. No reference to the native Android host.
(() => {
  const c = window.__context;
  window.__vars = c.vars || {};
  const events = new EventTarget();
  const helper = {
    getVariables: () => window.__vars,
    replaceVariables: object => window.__vars = object,
    insertVariables: object => Object.assign(window.__vars, object),
    getChatMessages: () => c.messages,
    getLastMessageId: () => c.messages.length - 1,
    getCurrentMessageId: () => c.messages.length - 1,
    eventOn: (s, fn) => events.addEventListener(s, e => fn(...e.detail)),
    eventEmit: (s, ...args) => events.dispatchEvent(new CustomEvent(s, { detail: args }))
  };
  Object.assign(window, helper);
  window.TavernHelper = helper;
  window.Mvu = {
    getMvuData: () => ({stat_data:window.__vars}),
    replaceMvuData: data => helper.replaceVariables(data.stat_data)
  };
  window.SillyTavern = { getContext: () => ({chat:c.messages, name1:c.user, name2:c.char}) };
  window.addEventListener('load', () => helper.eventEmit('MESSAGE_RENDERED', helper.getLastMessageId()));
})();
