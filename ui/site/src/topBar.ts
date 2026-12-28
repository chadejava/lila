import { blurIfEscape, blurIfPrimaryClick, memoize } from 'lib';
import { clamp } from 'lib/algo';
import { isTouchDevice } from 'lib/device';
import { pubsub } from 'lib/pubsub';
import { wsSend } from 'lib/socket';
import { spinnerHtml } from 'lib/view';

import { loadCss, loadEsm } from './asset';
import { addClinputKeyHandler } from './clinput';

export default function () {
  const top = document.getElementById('top')!;

  const initiatingHtml = `<div class="initiating">${spinnerHtml}</div>`;
  const isVisible = (selector: string) => {
    const el = document.querySelector(selector);
    const display = el && window.getComputedStyle(el).display;
    return display && display !== 'none';
  };

  // On touchscreens, clicking the top menu element expands it. There's no top link.
  // Only for mq-topnav-visible in ui/lib/css/abstract/_media-queries.scss
  if ('ontouchstart' in window && window.matchMedia('(min-width: 1020px)').matches)
    $('#topnav section > a').removeAttr('href');

  const blockBodyScroll = (e: Event) => {
    // on iOS, overflow: hidden isn't sufficient
    if (!document.getElementById('topnav')!.contains(e.target as HTMLElement)) e.preventDefault();
  };

  $('#tn-tg').on('change', e => {
    const menuOpen = (e.target as HTMLInputElement).checked;
    if (menuOpen) {
      document.body.addEventListener('touchmove', blockBodyScroll, { passive: false });
      $(e.target).addClass('opened');
    } else {
      document.body.removeEventListener('touchmove', blockBodyScroll);
      setTimeout(() => $(e.target).removeClass('opened'), 200);
    }
    document.body.classList.toggle('masked', menuOpen);
  });

  $(top).on('click', '.toggle', function (this: HTMLElement, e: Event) {
    blurIfPrimaryClick(e);
    const $p = $(this).parent().toggleClass('shown');
    $p.siblings('.shown').removeClass('shown');
    setTimeout(() => {
      const handler = (e: Event) => {
        const target = e.target as HTMLElement;
        if (!target.isConnected || $p[0]?.contains(target)) return;
        $p.removeClass('shown');
        $('html').off('click', handler);
      };
      $('html').on('click', handler);
    }, 10);
    return false;
  });

  {
    // challengeApp
    let instance: Promise<any> | undefined;
    const $toggle = $('#challenge-toggle');
    const $countSpan = $toggle.find('span');
    $toggle.one('mouseover click', () => load());
    const load = function (data?: any) {
      if (instance) return;
      const $el = $('#challenge-app').html(initiatingHtml);
      loadCss({ key: 'challenge' });
      instance = loadEsm('challenge', {
        init: {
          el: $el[0],
          data,
          show() {
            if (!isVisible('#challenge-app')) $toggle.trigger('click');
          },
          setCount(nb: number) {
            const newTitle = $countSpan.attr('title')!.replace(/\d+/, nb.toString());
            $countSpan.data('count', nb).attr('title', newTitle).attr('aria-label', newTitle);
          },
          pulse() {
            $toggle.addClass('pulse');
          },
        },
      });
    };
    pubsub.on('socket.in.challenges', async data => {
      if (!instance) load(data);
      else (await instance).update(data);
    });

    pubsub.on('challenge-app.open', () => $toggle.trigger('click'));
  }

  {
    // notifyApp
    let instance: Promise<any> | undefined;
    const $toggle = $('#notify-toggle');
    const $countSpan = $toggle.find('span');
    const selector = '#notify-app';

    const load = (data?: any) => {
      if (instance) return;
      const $el = $('#notify-app').html(initiatingHtml);
      loadCss({ key: 'notify' });
      instance = loadEsm('notify', {
        init: {
          el: $el.empty()[0],
          data,
          isVisible: () => isVisible(selector),
          updateUnread(nb: number | 'increment') {
            const existing = ($countSpan.data('count') as number) || 0;
            if (nb === 'increment') nb = existing + 1;
            if (this.isVisible()) nb = 0;
            const newTitle = $countSpan.attr('title')!.replace(/\d+/, nb.toString());
            $countSpan.data('count', nb).attr('title', newTitle).attr('aria-label', newTitle);
            return nb && nb !== existing;
          },
          show() {
            if (!isVisible(selector)) $toggle.trigger('click');
          },
          setNotified() {
            wsSend('notified');
          },
          pulse() {
            $toggle.addClass('pulse');
          },
        },
      });
    };

    $toggle
      .one('mouseover click', () => load())
      .on('click', () => {
        if ('Notification' in window) Notification.requestPermission();
        setTimeout(async () => {
          if (instance && isVisible(selector)) (await instance).onShow();
        }, 200);
      });

    pubsub.on('socket.in.notifications', async data => {
      if (!instance) load(data);
      else (await instance).update(data);
    });
    pubsub.on('notify-app.set-read', async user => {
      if (!instance) load();
      else (await instance).setMsgRead(user);
    });
  }

  {
    // dasher
    const load = memoize(() => loadEsm('dasher'));
    $('#top .dasher .toggle').one('mouseover click', function (this: HTMLElement) {
      $(this).removeAttr('href');
      loadCss({ key: 'dasher' });
      load();
    });
    // chessmen: the settings button of the chess.men site links here with #settings: open the settings menu
    if (location.hash === '#settings')
      setTimeout(() => document.querySelector<HTMLElement>('#top .dasher .toggle')?.click(), 300);
  }

  {
    // chessmen: M-127, the person menu's items come from the chess.men site (one list for both sites). Read after
    // the page is ready, with the chess.men cookie; no answer, a wrong account or an error: the page keeps its
    // own My games and Sign out. Never waits longer than 4 seconds and never blocks the page or a game.
    const menu = document.querySelector<HTMLElement>('#top details.cm-user[data-cm-menu]');
    const url = menu?.dataset.cmMenu;
    // chessmen: M-249, the bell shows the number of chess.men notifications (the menu's "notifications" item).
    // Quiet during a running game (the round page's play controls are there): it appears after the game.
    const bell = document.querySelector<HTMLAnchorElement>('#top a.cm-bell');
    const playing = () => !!document.querySelector('main.round .rcontrols .ricons');
    const showBell = (item?: { label: string; url: string; badge?: string }) => {
      const count = bell?.querySelector<HTMLElement>('.cm-bell__count');
      if (!bell || !count || !item || !/^https?:\/\//.test(item.url)) return;
      bell.href = item.url;
      bell.title = item.label;
      bell.setAttribute('aria-label', item.badge ? `${item.label} (${item.badge})` : item.label);
      count.textContent = item.badge || '';
      count.hidden = !item.badge;
      bell.hidden = false;
    };
    let quietTimer = 0;
    const loadMenu = () => {
      if (!menu || !url) return;
      const abort = new AbortController();
      const timer = setTimeout(() => abort.abort(), 4000);
      fetch(url, { credentials: 'include', signal: abort.signal, cache: 'no-store' })
        .then(r => (r.ok ? r.json() : undefined))
        .then((d?: { items?: { key: string; label: string; url: string; badge?: string }[] | null }) => {
          if (!Array.isArray(d?.items)) return;
          const notes = d.items.find(i => i.key === 'notifications');
          if (!document.querySelector('main.round')) showBell(notes);
          else if (!quietTimer)
            // a game page: look again every few seconds; the bell shows once no game is running here
            quietTimer = window.setInterval(() => {
              if (playing()) {
                if (bell) bell.hidden = true;
              } else if (bell?.hidden) {
                window.clearInterval(quietTimer);
                quietTimer = -1;
                loadMenu(); // the number after the game
              }
            }, 3000);
          else if (quietTimer === -1) showBell(notes);
          const list = menu.querySelector<HTMLElement>('.cm-user__menu');
          const signOut = list?.querySelector('form');
          if (!list || !signOut || !d.items.length) return;
          list.querySelectorAll('a.cm-user__item').forEach(a => a.remove());
          for (const item of d.items) {
            if (item.key === 'signout') continue; // this site's own sign-out form (signs out of both sites)
            if (!/^https?:\/\//.test(item.url)) continue;
            const a = document.createElement('a');
            a.className = 'cm-user__item' + (item.badge ? ' cm-user__item--notes' : '');
            a.href = item.url;
            a.textContent = item.label;
            if (item.badge) {
              const count = document.createElement('span');
              count.className = 'cm-user__count';
              count.textContent = item.badge;
              a.appendChild(count);
            }
            list.insertBefore(a, signOut);
          }
        })
        .catch(() => {})
        .finally(() => clearTimeout(timer));
    };
    if (menu && url && 'AbortController' in window) setTimeout(loadMenu, 50);
  }

  {
    // cli
    const $wrap = $('#clinput');
    if (!$wrap.length) return;
    const $input = $wrap.find('input');
    let clicked = false;
    addClinputKeyHandler({ input: $input[0] as HTMLInputElement });
    $input.on({
      keydown: blurIfEscape,
      click: () => {
        clicked = true;
      },
      blur() {
        clicked = false;
        $input.val('');
        $('body').removeClass('clinput');
      },
      focus() {
        $('body').addClass('clinput');
      },
    });
    $wrap.find('a').on({
      click() {
        $('body').hasClass('clinput') ? $input[0]!.blur() : $input[0]!.focus();
      },
    });
    if (!isTouchDevice())
      $wrap.on('mouseenter', () => {
        if ($input[0] !== document.activeElement) $input[0]!.focus();
      });
    $wrap.on('mouseleave', () => {
      if (!clicked && !$input.val()) $input[0]!.blur();
    });
    site.mousetrap
      .bind('/', () => {
        $input.val('/');
        $input[0]!.focus();
        top.classList.remove('hide');
      })
      .bind('s', () => {
        $input[0]!.focus();
        top.classList.remove('hide');
      });
  }

  {
    // stick top bar
    let lastY = window.scrollY;
    if (lastY > 0) top.classList.add('scrolled');

    window.addEventListener(
      'scroll',
      () => {
        const y = window.scrollY;
        top.classList.toggle('scrolled', y > 0);
        if (y > lastY + 10) top.classList.add('hide');
        else if (y <= clamp(lastY - 20, { min: 0, max: document.body.scrollHeight - window.innerHeight }))
          top.classList.remove('hide');
        else return;

        lastY = Math.max(0, y);
      },
      { passive: true },
    );

    if (!isTouchDevice() || site.blindMode || !document.querySelector('main.analyse')) return;

    // double tap to align top of board with viewport
    document.querySelector<HTMLElement>('.main-board')?.addEventListener(
      'dblclick',
      e => {
        lastY = -9999;
        window.scrollTo({
          top: parseInt(window.getComputedStyle(document.body).getPropertyValue('---site-header-height')),
          behavior: 'instant',
        });
        e.preventDefault();
      },
      { passive: true },
    );
  }
}
