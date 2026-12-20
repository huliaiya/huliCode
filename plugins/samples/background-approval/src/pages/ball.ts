import { createApp } from 'vue';
import App from './ball.vue';

const app = createApp(App);
if (window.HuliCodeUI) app.use(window.HuliCodeUI);
app.mount('#app');
