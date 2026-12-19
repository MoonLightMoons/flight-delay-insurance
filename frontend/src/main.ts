import { createApp } from 'vue'
import App from './App.vue'
import router from './router'
import './styles/main.css'

createApp(App).use(router).mount('#app')

// 外部字体晚于首屏加载，网络不可用时仍可立即使用系统字体。
function loadFonts() {
  const link = document.createElement('link')
  link.rel = 'stylesheet'
  link.href = 'https://fonts.googleapis.com/css2?family=Inter:wght@400;500;600;700;800&family=JetBrains+Mono:wght@400;500;600;700&family=Noto+Sans+SC:wght@400;500;600;700;800;900&family=Plus+Jakarta+Sans:wght@600;700;800&display=swap'
  document.head.append(link)
}
if (document.readyState === 'complete') setTimeout(loadFonts, 0)
else window.addEventListener('load', () => setTimeout(loadFonts, 0), { once: true })
