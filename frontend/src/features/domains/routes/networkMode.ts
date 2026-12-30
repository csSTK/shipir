import i18n from 'i18next'

/** Plain-language reason why a container with this network mode cannot be published. */
export function describeNetworkMode(mode: string | undefined): string {
  switch (mode) {
    case 'host':
    case 'none':
    case 'container':
      return i18n.t(`domains:networkMode.${mode}`)
    default:
      return i18n.t('domains:networkMode.other')
  }
}
