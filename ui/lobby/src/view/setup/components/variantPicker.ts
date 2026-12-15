import perfIcons from 'lib/game/perfIcons';
import { option } from 'lib/setup/option';
import * as licon from 'lib/licon';
import { dataIcon, enter, hl, onChange } from 'lib/view';

import { variantsForGameType } from '@/options';
import type SetupController from '@/setupCtrl';

export const variantPicker = (setupCtrl: SetupController) => {
  if (site.blindMode) {
    return hl('div.variant.label-select', [
      hl('label', { attrs: { for: 'sf_variant' } }, i18n.site.variant),
      hl(
        'select#sf_variant',
        { on: onChange(setupCtrl.variant) },
        variantsForGameType(setupCtrl.gameType!).map(variant =>
          option({ key: variant, name: i18n.variant[variant] }, setupCtrl.variant()),
        ),
      ),
    ]);
  }

  const currentVariant = setupCtrl.variant();
  // chessmen: "Surprise me" (friend challenges only): an extra line; the server picks the position
  const surpriseOn = setupCtrl.isSurprise();
  const surpriseName = setupCtrl.root.opts.cmText?.['play.surprise.name'] ?? 'Surprise me';
  const surpriseDesc = setupCtrl.root.opts.cmText?.['play.surprise.desc'] ??
    'A position chosen for you, revealed when the game starts';
  const pick = (v: VariantKey | 'surprise') => {
    setupCtrl.surprise(v === 'surprise');
    setupCtrl.variant(v === 'surprise' ? 'standard' : v);
  };
  const isOpen = setupCtrl.variantMenuOpen();
  const inputId = 'mselect-variant';

  const toggleVariant = () => setupCtrl.toggleVariantMenu();
  const updateCheckboxAndToggle = () => {
    const checkbox = document.querySelector<HTMLInputElement>(`#${inputId}`);
    if (checkbox) checkbox.checked = false;
    toggleVariant();
  };

  const children = [
    hl('input.mselect__toggle', {
      attrs: { type: 'checkbox', id: inputId },
      on: { change: toggleVariant },
    }),
    hl(
      'label.mselect__label',
      {
        attrs: { for: inputId },
      },
      [
        hl('span.icon', { attrs: dataIcon(surpriseOn ? licon.Star : perfIcons[currentVariant]) }),
        hl('div.text', [
          hl('span.name', surpriseOn ? surpriseName : i18n.variant[currentVariant]),
          hl('span.desc', surpriseOn ? surpriseDesc : i18n.variant[`${currentVariant}Title`]),
        ]),
      ],
    ),
  ];

  if (isOpen) {
    children.push(
      hl('div.fullscreen-mask', { on: { click: updateCheckboxAndToggle } }),
      hl(
        'div.mselect__list',
        hl(
          'table',
          hl(
            'tbody',
            [
              ...variantsForGameType(setupCtrl.gameType!),
              ...(setupCtrl.gameType === 'friend' ? (['surprise'] as const) : []),
            ].map(v =>
              hl(
                'tr.mselect__item',
                {
                  class: { current: v === 'surprise' ? surpriseOn : !surpriseOn && v === setupCtrl.variant() },
                  attrs: { tabindex: '0' },
                  on: {
                    click: () => {
                      pick(v);
                      updateCheckboxAndToggle();
                    },
                    keydown: enter(() => {
                      pick(v);
                      updateCheckboxAndToggle();
                    }),
                  },
                },
                v === 'surprise'
                  ? [
                      hl('td.icon', hl('span', { attrs: dataIcon(licon.Star) })),
                      hl('td.name', surpriseName),
                      hl('td.desc', surpriseDesc),
                    ]
                  : [
                      hl('td.icon', hl('span', { attrs: dataIcon(perfIcons[v]) })),
                      hl('td.name', i18n.variant[v]),
                      hl('td.desc', i18n.variant[`${v}Title`]),
                    ],
              ),
            ),
          ),
        ),
      ),
    );
  }

  return hl(
    'div.mselect',
    {
      class: { mselect__active: isOpen },
    },
    children,
  );
};
