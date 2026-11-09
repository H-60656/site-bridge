// FontAwesome 按需图标清单（B 批体积优化）
//
// 背景：原来 main.ts 里 `import { fas } from '@fortawesome/free-solid-svg-icons'`
// 把三个包（fas/far/fab 合计 7.87 MB、5728 个文件）整体注册进 library。
// 这里改成「按名字深路径 import」：`@fortawesome/free-solid-svg-icons/faAngleLeft`
// 直接命中单文件，不会经包根 index 拉全量。
//
// 注意：模板里用的是字符串形式 <font-awesome-icon icon="fa-solid fa-angle-left" />，
// 所以仍然必须走 library.add，只是注册集合从「全量」缩到「实际用到」。
// 新增图标时：在这里加一行深路径 import，并把它加到下面对应的数组。

import { library } from '@fortawesome/fontawesome-svg-core';

// ---- solid (fas) ----
import { faAlignRight } from '@fortawesome/free-solid-svg-icons/faAlignRight';
import { faAngleDown } from '@fortawesome/free-solid-svg-icons/faAngleDown';
import { faAngleLeft } from '@fortawesome/free-solid-svg-icons/faAngleLeft';
import { faAngleRight } from '@fortawesome/free-solid-svg-icons/faAngleRight';
import { faBars } from '@fortawesome/free-solid-svg-icons/faBars';
import { faBatteryEmpty } from '@fortawesome/free-solid-svg-icons/faBatteryEmpty';
import { faBatteryFull } from '@fortawesome/free-solid-svg-icons/faBatteryFull';
import { faBatteryHalf } from '@fortawesome/free-solid-svg-icons/faBatteryHalf';
import { faBatteryQuarter } from '@fortawesome/free-solid-svg-icons/faBatteryQuarter';
import { faBatteryThreeQuarters } from '@fortawesome/free-solid-svg-icons/faBatteryThreeQuarters';
import { faBolt } from '@fortawesome/free-solid-svg-icons/faBolt';
import { faChartSimple } from '@fortawesome/free-solid-svg-icons/faChartSimple';
import { faCheck } from '@fortawesome/free-solid-svg-icons/faCheck';
import { faChevronDown } from '@fortawesome/free-solid-svg-icons/faChevronDown';
import { faCircleExclamation } from '@fortawesome/free-solid-svg-icons/faCircleExclamation';
import { faCircleQuestion } from '@fortawesome/free-solid-svg-icons/faCircleQuestion';
import { faCircleUser } from '@fortawesome/free-solid-svg-icons/faCircleUser';
import { faComments } from '@fortawesome/free-solid-svg-icons/faComments';
import { faCompress } from '@fortawesome/free-solid-svg-icons/faCompress';
import { faDesktop } from '@fortawesome/free-solid-svg-icons/faDesktop';
import { faDownload } from '@fortawesome/free-solid-svg-icons/faDownload';
import { faEllipsisVertical } from '@fortawesome/free-solid-svg-icons/faEllipsisVertical';
import { faEthernet } from '@fortawesome/free-solid-svg-icons/faEthernet';
import { faExpand } from '@fortawesome/free-solid-svg-icons/faExpand';
import { faFileLines } from '@fortawesome/free-solid-svg-icons/faFileLines';
import { faFilm } from '@fortawesome/free-solid-svg-icons/faFilm';
import { faForwardFast } from '@fortawesome/free-solid-svg-icons/faForwardFast';
import { faGavel } from '@fortawesome/free-solid-svg-icons/faGavel';
import { faHeart } from '@fortawesome/free-solid-svg-icons/faHeart';
import { faImages } from '@fortawesome/free-solid-svg-icons/faImages';
import { faLanguage } from '@fortawesome/free-solid-svg-icons/faLanguage';
import { faLaptop } from '@fortawesome/free-solid-svg-icons/faLaptop';
import { faLock } from '@fortawesome/free-solid-svg-icons/faLock';
import { faLockOpen } from '@fortawesome/free-solid-svg-icons/faLockOpen';
import { faMagnifyingGlass } from '@fortawesome/free-solid-svg-icons/faMagnifyingGlass';
import { faMobileScreen } from '@fortawesome/free-solid-svg-icons/faMobileScreen';
import { faNetworkWired } from '@fortawesome/free-solid-svg-icons/faNetworkWired';
import { faPause } from '@fortawesome/free-solid-svg-icons/faPause';
import { faPenToSquare } from '@fortawesome/free-solid-svg-icons/faPenToSquare';
import { faPictureInPicture } from '@fortawesome/free-solid-svg-icons/faPictureInPicture';
import { faPlay } from '@fortawesome/free-solid-svg-icons/faPlay';
import { faPlus } from '@fortawesome/free-solid-svg-icons/faPlus';
import { faRotate } from '@fortawesome/free-solid-svg-icons/faRotate';
import { faRotateRight } from '@fortawesome/free-solid-svg-icons/faRotateRight';
import { faServer } from '@fortawesome/free-solid-svg-icons/faServer';
import { faSignal } from '@fortawesome/free-solid-svg-icons/faSignal';
import { faSlash } from '@fortawesome/free-solid-svg-icons/faSlash';
import { faSpinner } from '@fortawesome/free-solid-svg-icons/faSpinner';
import { faStop } from '@fortawesome/free-solid-svg-icons/faStop';
import { faThumbtack } from '@fortawesome/free-solid-svg-icons/faThumbtack';
import { faTrashCan } from '@fortawesome/free-solid-svg-icons/faTrashCan';
import { faTv } from '@fortawesome/free-solid-svg-icons/faTv';
import { faUpRightFromSquare } from '@fortawesome/free-solid-svg-icons/faUpRightFromSquare';
import { faVideo } from '@fortawesome/free-solid-svg-icons/faVideo';
import { faWifi } from '@fortawesome/free-solid-svg-icons/faWifi';
import { faXmark } from '@fortawesome/free-solid-svg-icons/faXmark';

// ---- regular (far) ----
import { faCamera as faCameraRegular } from '@fortawesome/free-regular-svg-icons/faCamera';
import { faCirclePlay as faCirclePlayRegular } from '@fortawesome/free-regular-svg-icons/faCirclePlay';
import { faClock as faClockRegular } from '@fortawesome/free-regular-svg-icons/faClock';
import { faEye as faEyeRegular } from '@fortawesome/free-regular-svg-icons/faEye';
import { faHeart as faHeartRegular } from '@fortawesome/free-regular-svg-icons/faHeart';
import { faHouse as faHouseRegular } from '@fortawesome/free-regular-svg-icons/faHouse';
import { faUser as faUserRegular } from '@fortawesome/free-regular-svg-icons/faUser';

// ---- brands (fab) ----
import { faAndroid } from '@fortawesome/free-brands-svg-icons/faAndroid';
import { faApple } from '@fortawesome/free-brands-svg-icons/faApple';
import { faArchLinux } from '@fortawesome/free-brands-svg-icons/faArchLinux';
import { faDebian } from '@fortawesome/free-brands-svg-icons/faDebian';
import { faFedora } from '@fortawesome/free-brands-svg-icons/faFedora';
import { faLinux } from '@fortawesome/free-brands-svg-icons/faLinux';
import { faSuse } from '@fortawesome/free-brands-svg-icons/faSuse';
import { faUbuntu } from '@fortawesome/free-brands-svg-icons/faUbuntu';
import { faWindows } from '@fortawesome/free-brands-svg-icons/faWindows';

/** 实际在模板里以 `fa-solid fa-xxx` 形式引用的图标 */
export const solidIcons = [
  faAlignRight,
  faAngleDown,
  faAngleLeft,
  faAngleRight,
  faBars,
  faBatteryEmpty,
  faBatteryFull,
  faBatteryHalf,
  faBatteryQuarter,
  faBatteryThreeQuarters,
  faBolt,
  faChartSimple,
  faCheck,
  faChevronDown,
  faCircleExclamation,
  faCircleQuestion,
  faCircleUser,
  faComments,
  faCompress,
  faDesktop,
  faDownload,
  faEllipsisVertical,
  faEthernet,
  faExpand,
  faFileLines,
  faFilm,
  faForwardFast,
  faGavel,
  faHeart,
  faImages,
  faLanguage,
  faLaptop,
  faLock,
  faLockOpen,
  faMagnifyingGlass,
  faMobileScreen,
  faNetworkWired,
  faPause,
  faPenToSquare,
  faPictureInPicture,
  faPlay,
  faPlus,
  faRotate,
  faRotateRight,
  faServer,
  faSignal,
  faSlash,
  faSpinner,
  faStop,
  faThumbtack,
  faTrashCan,
  faTv,
  faUpRightFromSquare,
  faVideo,
  faWifi,
  faXmark,
];

/** 实际在模板里以 `fa-regular fa-xxx` 形式引用的图标 */
export const regularIcons = [
  faCameraRegular,
  faCirclePlayRegular,
  faClockRegular,
  faEyeRegular,
  faHeartRegular,
  faHouseRegular,
  faUserRegular,
];

/** 实际在模板里以 `fa-brands fa-xxx` 形式引用的图标 */
export const brandIcons = [
  faAndroid,
  faApple,
  faArchLinux,
  faDebian,
  faFedora,
  faLinux,
  faSuse,
  faUbuntu,
  faWindows,
];

/** 把清单里所有图标注册进 FontAwesome library（供字符串 icon="fa-solid fa-xxx" 解析） */
export function registerFontAwesomeIcons() {
  library.add(...solidIcons, ...regularIcons, ...brandIcons);
}

