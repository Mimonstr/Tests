import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Класс для работы с API Честного знака с ограничением на количество запросов и поддержкой аутентификации
 */
public class CrptApi
{
    private final int requestLimit;
    private final long timeUnitMillis;
    private final List<Long> requestTimestamps;
    private final ReentrantLock lock;
    private final HttpClient httpClient;
    private final String authToken;
    private static final int MAX_RETRIES = 3;
    private static final int INITIAL_BACKOFF = 1000; // 1 секунда

    /**
     * Создает экземпляр API с ограничением на количество запросов
     *
     * @param timeUnit     временной интервал (секунда, минута и т.д.)
     * @param requestLimit максимальное количество запросов в указанный интервал
     * @param authToken    токен аутентификации для доступа к API
     */
    public CrptApi(TimeUnit timeUnit, int requestLimit, String authToken)
    {
        if (requestLimit <= 0)
        {
            throw new IllegalArgumentException("Request limit must be positive");
        }
        if (authToken == null || authToken.isEmpty())
        {
            throw new IllegalArgumentException("Auth token cannot be null or empty");
        }
        this.requestLimit = requestLimit;
        this.timeUnitMillis = timeUnit.toMillis(1);
        this.requestTimestamps = new ArrayList<>(requestLimit);
        this.lock = new ReentrantLock();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .build();
        this.authToken = authToken;
    }

    /**
     * Создает документ для ввода товара в оборот
     *
     * @param document  объект документа в формате, соответствующем API
     * @param signature подпись документа
     * @throws ApiException при ошибках выполнения запроса к API
     */
    public void createDocument(Object document, String signature) throws ApiException
    {
        try
        {
            lock.lock();
            waitForQuota();
            sendCreateDocumentRequest(document, signature);
        }
        catch (InterruptedException e)
        {
            throw new RuntimeException(e);
        }
        finally
        {
            lock.unlock();
        }
    }

    /**
     * Ждет, пока не освободится квота для выполнения запроса
     */
    private void waitForQuota() throws InterruptedException
    {
        while (true)
        {
            long currentTime = System.currentTimeMillis();

            // Удаляем старые метки времени, вышедшие за пределы окна
            while (!requestTimestamps.isEmpty() &&
                    currentTime - requestTimestamps.get(0) >= timeUnitMillis)
            {
                requestTimestamps.remove(0);
            }

            // Если есть свободная квота
            if (requestTimestamps.size() < requestLimit)
            {
                requestTimestamps.add(currentTime);
                return;
            }

            // Ждем до конца текущего окна
            long timeToWait = timeUnitMillis - (currentTime - requestTimestamps.get(0));
            if (timeToWait > 0)
            {
                lock.unlock();
                try
                {
                    Thread.sleep(timeToWait);
                }
                finally
                {
                    lock.lock();
                }
            }
            // Если время ожидания <= 0, продолжаем цикл для проверки квоты
        }
    }

    /**
     * Отправляет запрос создания документа с повторными попытками
     */
    private void sendCreateDocumentRequest(Object document, String signature) throws ApiException
    {
        String jsonBody = JsonConverter.toJson(document, signature);
        HttpRequest request = createHttpRequest(jsonBody);

        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++)
        {
            try
            {
                HttpResponse<String> response = httpClient.send(
                        request,
                        HttpResponse.BodyHandlers.ofString()
                );

                if (response.statusCode() == 200)
                {
                    return; // Успех
                }

                // Обработка специфичных для API ошибок
                if (response.statusCode() == 429)
                {
                    // API присылает 429 при превышении лимита, хотя мы уже контролируем квоту
                    // Возможно, есть дополнительные лимиты на стороне сервера
                    if (attempt < MAX_RETRIES)
                    {
                        int waitTime = INITIAL_BACKOFF * attempt;
                        Thread.sleep(waitTime);
                        continue;
                    }
                }

                throw new ApiException(
                        "API request failed with status " + response.statusCode() +
                                ". Response: " + response.body(),
                        response.statusCode()
                );

            }
            catch (IOException e)
            {
                // Обработка сетевых ошибок
                if (attempt == MAX_RETRIES)
                {
                    throw new ApiException("Network error after " + MAX_RETRIES + " attempts: " + e.getMessage(), 0);
                }
                // Экспоненциальная задержка перед повторной попыткой
                int waitTime = INITIAL_BACKOFF * attempt;
                try
                {
                    Thread.sleep(waitTime);
                }
                catch (InterruptedException ie)
                {
                    Thread.currentThread().interrupt();
                    throw new ApiException("Request interrupted: " + ie.getMessage(), 0);
                }
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
                throw new ApiException("Request interrupted: " + e.getMessage(), 0);
            }
        }
    }

    private HttpRequest createHttpRequest(String jsonBody)
    {
        return HttpRequest.newBuilder()
                .uri(URI.create("https://ismp.crpt.ru/api/v3/lk/documents/create"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + authToken) // Добавлен заголовок аутентификации
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();
    }

    // Внутренние классы для поддержки функционала
    private static class JsonConverter
    {
        static String toJson(Object document, String signature)
        {
            // В реальной реализации использовать библиотеку вроде Jackson
            // Здесь упрощенная реализация для примера
            return String.format(
                    "{\"document\":%s,\"signature\":\"%s\"}",
                    document.toString().replace("\"", "\\\""),
                    signature.replace("\"", "\\\"")
            );
        }
    }

    public static class ApiException extends Exception
    {
        private final int statusCode;

        ApiException(String message, int statusCode)
        {
            super(message);
            this.statusCode = statusCode;
        }

        public int getStatusCode()
        {
            return statusCode;
        }
    }

    // Для тестирования
    public static void main(String[] args)
    {
        // В реальном использовании authToken должен быть получен через метод аутентификации API
        String authToken = "ваш_токен_аутентификации_здесь"; // Заменить

        CrptApi api = new CrptApi(TimeUnit.MINUTES, 10, authToken); // 10 запросов в минуту

        try
        {
            // Пример использования
            Object document = new Document("Молоко", "0123456789");
            api.createDocument(document, "valid_signature_here");
            System.out.println("Document created successfully");
        }
        catch (ApiException e)
        {
            System.err.println("Error creating document: " + e.getMessage());
            if (e.getStatusCode() != 0)
            {
                System.err.println("Status code: " + e.getStatusCode());
            }
        }
    }

    // Пример документа для тестирования
    private static class Document
    {
        private final String description;
        private final String gtin;

        Document(String description, String gtin)
        {
            this.description = description;
            this.gtin = gtin;
        }

        @Override
        public String toString()
        {
            return String.format(
                    "{\"description\":\"%s\",\"gtin\":\"%s\"}",
                    description.replace("\"", "\\\""),
                    gtin
            );
        }
    }
}