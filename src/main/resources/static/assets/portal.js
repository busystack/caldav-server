'use strict';
document.querySelectorAll('[data-copy]').forEach(button => {
  button.addEventListener('click', async () => {
    const target = document.getElementById(button.dataset.copy);
    let status = button.parentElement.querySelector('[data-copy-feedback]');
    if (!status) {
      status = document.createElement('span');
      status.dataset.copyFeedback = '';
      status.setAttribute('role', 'status');
      status.setAttribute('aria-live', 'polite');
      button.insertAdjacentElement('afterend', status);
    }
    try {
      await navigator.clipboard.writeText(target.value ?? target.textContent);
      status.textContent = button.dataset.copyMessage || (button.dataset.copy.includes('username') ? 'Username copied.' : button.dataset.copy === 'issued-secret' ? 'Password copied.' : 'Server address copied.');
    } catch {
      status.textContent = 'Copy failed. Select the text and use your browser’s Copy command.';
    }
  });
});

const errorSummary = document.querySelector('[data-error-summary]');
if (errorSummary) {
  errorSummary.focus();
  errorSummary.querySelectorAll('a[href^="#"]').forEach(link => link.addEventListener('click', event => {
    const field = document.getElementById(link.hash.slice(1));
    if (field) { event.preventDefault(); field.closest('details')?.setAttribute('open', ''); field.focus(); }
  }));
}

const oneTimeReturn = document.querySelector('[data-one-time-return]');
if (oneTimeReturn) {
  window.addEventListener('pagehide', () => {
    document.querySelectorAll('[data-one-time-secret]').forEach(node => {
      node.replaceChildren(document.createTextNode('The secret is no longer displayed.'));
    });
  });
  window.addEventListener('pageshow', event => {
    if (event.persisted) window.location.replace(oneTimeReturn.href);
  });
}

document.querySelectorAll('form[data-single-submit]').forEach(form => {
  let submitted = false;
  const button = form.querySelector('button[type="submit"], button:not([type])');
  const original = button?.textContent;
  form.addEventListener('submit', event => {
    if (event.defaultPrevented) return;
    if (submitted) { event.preventDefault(); return; }
    submitted = true;
    if (button) { button.disabled = true; button.textContent = form.dataset.singleSubmit; }
    form.setAttribute('aria-busy', 'true');
  });
  window.addEventListener('pageshow', event => {
    if (!event.persisted) return;
    submitted = false;
    if (button) { button.disabled = false; button.textContent = original; }
    form.removeAttribute('aria-busy');
  });
});

const menu = document.querySelector('.section-disclosure');
if (menu) {
  const desktop = window.matchMedia('(min-width: 58rem)');
  const updateMenu = () => { menu.open = desktop.matches; };
  desktop.addEventListener('change', updateMenu);
  updateMenu();
  menu.addEventListener('keydown', event => {
    if (event.key === 'Escape' && menu.open && !desktop.matches) {
      menu.open = false;
      menu.querySelector('summary').focus();
    }
  });
}

document.querySelectorAll('[data-password-policy]').forEach(form => {
  const password = form.elements.password;
  const confirmation = form.elements.confirmation;
  const show = form.querySelector('[data-show-password]');
  if (show) {
    show.hidden = false;
    show.addEventListener('click', () => {
      const visible = password.type === 'password';
      password.type = visible ? 'text' : 'password';
      if (confirmation) confirmation.type = password.type;
      show.textContent = visible ? 'Hide passwords' : 'Show passwords';
    });
  }

  let localSummary;
  let localMessage;
  let invalidField;
  let originalDescription;
  let originalInvalid;
  const clear = () => {
    if (!invalidField) return;
    if (originalDescription == null) invalidField.removeAttribute('aria-describedby');
    else invalidField.setAttribute('aria-describedby', originalDescription);
    if (originalInvalid == null) invalidField.removeAttribute('aria-invalid');
    else invalidField.setAttribute('aria-invalid', originalInvalid);
    localSummary.remove();
    localMessage.remove();
    invalidField = null;
  };
  [password, confirmation].filter(Boolean).forEach(field => field.addEventListener('input', clear));
  form.addEventListener('submit', event => {
    clear();
    let message;
    if ([...password.value].length < 14 || [...password.value].length > 256
        || /[\uD800-\uDFFF]/u.test(password.value)) {
      invalidField = password;
      message = 'Use 14 to 256 Unicode characters. Avoid common or service-related passwords.';
    } else if (confirmation && confirmation.value !== password.value) {
      invalidField = confirmation;
      message = 'Enter the same password in both fields.';
    }
    if (!invalidField) return;
    event.preventDefault();
    localSummary = document.createElement('div');
    localSummary.className = 'notice error-summary';
    localSummary.tabIndex = -1;
    localSummary.setAttribute('role', 'alert');
    const heading = document.createElement('h2');
    heading.textContent = 'Check the submitted details';
    const link = document.createElement('a');
    link.href = '#' + invalidField.id;
    link.textContent = message;
    link.addEventListener('click', event => {
      event.preventDefault();
      invalidField?.focus();
    });
    localSummary.append(heading, link);
    form.before(localSummary);
    localMessage = document.createElement('p');
    localMessage.className = 'field-error';
    localMessage.id = invalidField.id + '-local-error';
    localMessage.textContent = message;
    const anchor = invalidField.closest('label') || invalidField;
    anchor.after(localMessage);
    originalDescription = invalidField.getAttribute('aria-describedby');
    originalInvalid = invalidField.getAttribute('aria-invalid');
    invalidField.setAttribute('aria-invalid', 'true');
    invalidField.setAttribute('aria-describedby', [originalDescription, localMessage.id].filter(Boolean).join(' '));
    localSummary.focus();
  });
});

document.querySelectorAll('[data-collection-type]').forEach(form => {
  const heading = document.getElementById('creation-title');
  const submit = form.querySelector('button[type=submit]');
  const titles = {VEVENT: 'Create calendar', VTODO: 'Create task list', VJOURNAL: 'Create journal'};
  const update = () => {
    const title = titles[form.elements.component.value] || 'Create a resource';
    heading.textContent = title;
    submit.textContent = title;
  };
  form.addEventListener('change', update);
  update();
});

document.querySelectorAll('[data-resource-color]').forEach(form => {
  const button = form.querySelector('[data-color-picker]');
  const picker = form.querySelector('input[type=color]');
  button.hidden = false;
  button.addEventListener('click', () => {
    picker.hidden = false;
    const color = form.elements.color.value;
    if (/^#[\da-f]{6}([\da-f]{2})?$/i.test(color)) picker.value = color.slice(0, 7);
    picker.focus();
  });
  picker.addEventListener('change', () => {
    const alpha = /^#[\da-f]{8}$/i.test(form.elements.color.value) ? form.elements.color.value.slice(7) : '';
    form.elements.color.value = picker.value + alpha;
  });
});

// Clear account pages even if the final network request cannot complete.
// A local clear never claims that the server has completed a sign-out.
const signOut = document.querySelector('form[action$="/logout"]');
const signOutChannel = signOut && typeof BroadcastChannel === 'function'
  ? new BroadcastChannel('busystack-session-' + signOut.action) : null;
function clearAccountPage() {
  const explanation = document.createElement('p');
  explanation.textContent = 'This page was cleared. Reconnect to check your session or sign out.';
  const check = document.createElement('a');
  check.textContent = 'Check account access';
  check.href = new URL('./', signOut.action).href;
  document.title = 'BusyStack';
  document.head.querySelectorAll('meta[name^="csrf-"]').forEach(node => node.remove());
  document.body.replaceChildren(explanation, check);
}
if (signOut) {
  signOut.addEventListener('submit', event => {
    if (event.defaultPrevented) return;
    signOutChannel?.postMessage('clear');
    // Let native submission capture the form and its CSRF field first.
    setTimeout(clearAccountPage, 0);
  });
  signOutChannel?.addEventListener('message', event => {
    if (event.data === 'clear') clearAccountPage();
  });
  window.addEventListener('busystack-session-ended', clearAccountPage);
  window.addEventListener('pagehide', () => {
    signOutChannel?.close();
    clearAccountPage();
  });
  window.addEventListener('pageshow', event => {
    if (event.persisted && !oneTimeReturn) location.replace(new URL('./', signOut.action));
  });
}

const sessionWarning = document.querySelector('[data-session-warning]');
if (sessionWarning) {
  const stay = sessionWarning.querySelector('[data-session-stay]');
  const message = sessionWarning.querySelector('[data-session-message]');
  let idle = Number(sessionWarning.dataset.idle);
  let overall = Number(sessionWarning.dataset.overall);
  let offset = Number(sessionWarning.dataset.server) - Date.now();
  let timer;
  const update = () => {
    clearTimeout(timer);
    const remaining = Math.min(idle, overall) - (Date.now() + offset);
    if (remaining <= 0 && signOut) { clearAccountPage(); return; }
    sessionWarning.hidden = remaining > 120000;
    if (remaining > 120000) {
      timer = setTimeout(update, remaining - 120000);
      return;
    }
    stay.hidden = overall <= idle || remaining <= 0;
    message.textContent = remaining <= 0 ? 'This browser session may have ended. Sign in to continue.'
      : overall <= idle ? 'Your eight-hour sign-in limit is approaching. Sign in again to continue your work.'
        : 'Your browser session may end soon due to inactivity.';
    if (remaining > 0) timer = setTimeout(update, remaining);
  };
  stay.addEventListener('click', async () => {
    stay.disabled = true;
    try {
      const response = await fetch(sessionWarning.dataset.stay, {
        method: 'POST', cache: 'no-store', credentials: 'same-origin',
        headers: {'X-CSRF-TOKEN': sessionWarning.dataset.csrf, 'Accept': 'application/json'}
      });
      if (signOut && (response.redirected || [401, 403].includes(response.status))) {
        clearAccountPage();
        return;
      }
      if (!response.ok || response.redirected) throw new Error();
      const deadlines = await response.json();
      idle = deadlines.idleDeadline;
      overall = deadlines.overallDeadline;
      offset = deadlines.serverTime - Date.now();
      update();
    } catch {
      message.textContent = 'BusyStack could not extend this session. Sign in again to continue.';
      stay.hidden = true;
    } finally {
      stay.disabled = false;
      if (sessionWarning.hidden) document.getElementById('main')?.focus();
    }
  });
  update();
}
