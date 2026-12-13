import { createApp } from 'vue'
import './style.css'
import App from './App.vue'

// KernelSU 在 WebView 内提供此样式表，它不属于模块的打包资源。
if ('ksu' in window) {
  const colors = document.createElement('link')
  colors.rel = 'stylesheet'
  colors.href = '/internal/colors.css'
  document.head.append(colors)
}

createApp(App).mount('#app')
