import javax.smartcardio.*;
import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.util.List;

public class USIMCardReader extends JFrame
{
    private JTextArea resultArea;
    private JButton readButton;
    private JLabel statusLabel;

    public USIMCardReader()
    {
        setTitle("USIM Card Reader");
        setSize(600, 400);
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setLayout(new BorderLayout(10, 10));
        setLocationRelativeTo(null);

        // Панель управления
        JPanel controlPanel = new JPanel();
        readButton = new JButton("Считать данные с карты");
        readButton.setPreferredSize(new Dimension(200, 30));
        readButton.addActionListener(e -> startReading());
        controlPanel.add(readButton);

        statusLabel = new JLabel("Готов к работе");
        statusLabel.setBorder(BorderFactory.createEmptyBorder(10, 0, 0, 0));
        controlPanel.add(statusLabel);

        add(controlPanel, BorderLayout.NORTH);

        // Область результатов
        resultArea = new JTextArea();
        resultArea.setEditable(false);
        resultArea.setFont(new Font("Monospaced", Font.PLAIN, 12));
        JScrollPane scrollPane = new JScrollPane(resultArea);
        add(scrollPane, BorderLayout.CENTER);

        // Информационная панель
        JPanel infoPanel = new JPanel(new FlowLayout(FlowLayout.LEFT));
        infoPanel.setBorder(BorderFactory.createTitledBorder("Информация"));
        infoPanel.add(new JLabel("<html>Программа для чтения файла EFsume из DFtelecom на USIM-карте.<br>" +
                "Вставьте USIM-карту в ридер и нажмите кнопку 'Считать данные с карты'.</html>"));
        add(infoPanel, BorderLayout.SOUTH);
    }

    private void startReading()
    {
        readButton.setEnabled(false);
        statusLabel.setText("Поиск ридера...");
        resultArea.setText("");

        new Thread(() ->
        {
            try
            {
                String result = readEFsumeFromCard();
                SwingUtilities.invokeLater(() ->
                {
                    resultArea.setText(result);
                    statusLabel.setText("Чтение завершено успешно");
                    readButton.setEnabled(true);
                });
            }
            catch (Exception e)
            {
                SwingUtilities.invokeLater(() ->
                {
                    resultArea.setText("Ошибка: " + e.getMessage());
                    statusLabel.setText("Ошибка чтения");
                    readButton.setEnabled(true);
                });
            }
        }).start();
    }

    private String readEFsumeFromCard() throws Exception
    {
        // Получаем фабрику терминалов
        TerminalFactory factory = TerminalFactory.getDefault();
        List<CardTerminal> terminals = factory.terminals().list();

        if (terminals.isEmpty())
        {
            throw new Exception("Ридер смарт-карт не обнаружен");
        }

        statusLabel.setText("Найдено ридеров: " + terminals.size());

        CardTerminal terminal = null;
        for (CardTerminal t : terminals)
        {
            if (t.isCardPresent())
            {
                terminal = t;
                break;
            }
        }

        if (terminal == null)
        {
            throw new Exception("Карта не обнаружена в ридере");
        }

        statusLabel.setText("Подключение к карте...");

        // Подключаемся к карте
        Card card = terminal.connect("*");
        try
        {
            CardChannel channel = card.getBasicChannel();

            // Шаг 1: Выбираем USIM приложение
            statusLabel.setText("Выбор USIM приложения...");
            selectUSIMApplication(channel);

            // Шаг 2: Переходим в DFtelecom (7F10)
            statusLabel.setText("Поиск DFtelecom...");
            selectFile(channel, new byte[]{(byte) 0x7F, 0x10}, "DFtelecom");

            // Шаг 3: Выбираем EFsume (предполагаем, что это 6F38 - EFust)
            statusLabel.setText("Поиск EFsume...");
            selectFile(channel, new byte[]{(byte) 0x6F, 0x38}, "EFsume (6F38)");

            // Шаг 4: Читаем содержимое файла
            statusLabel.setText("Чтение содержимого...");
            byte[] fileData = readFileContent(channel);

            // Форматируем результат
            return formatFileData(fileData);

        }
        finally
        {
            card.disconnect(false);
        }
    }

    private void selectUSIMApplication(CardChannel channel) throws Exception
    {
        // AID для USIM приложения: A0 00 00 00 87 10 02
        byte[] usimAid = new byte[]{(byte) 0xA0, 0x00, 0x00, 0x00, (byte) 0x87, 0x10, 0x02};
        CommandAPDU command = new CommandAPDU(0x00, 0xA4, 0x04, 0x00, usimAid, 256);
        ResponseAPDU response = channel.transmit(command);

        if (response.getSW() != 0x9000)
        {
            throw new Exception(String.format("Не удалось выбрать USIM приложение (SW=%04X)", response.getSW()));
        }
    }

    private void selectFile(CardChannel channel, byte[] fileId, String fileDescription) throws Exception
    {
        CommandAPDU command = new CommandAPDU(0x00, 0xA4, 0x00, 0x00, fileId, 256);
        ResponseAPDU response = channel.transmit(command);

        if (response.getSW() != 0x9000)
        {
            throw new Exception(String.format("Не удалось найти %s (ID: %02X%02X, SW=%04X)",
                    fileDescription, fileId[0], fileId[1], response.getSW()));
        }
    }

    private byte[] readFileContent(CardChannel channel) throws Exception
    {
        // Попробуем прочитать как прозрачный файл (READ BINARY)
        CommandAPDU readCommand = new CommandAPDU(0x00, 0xB0, 0x00, 0x00, 256);
        ResponseAPDU response = channel.transmit(readCommand);

        if (response.getSW() == 0x9000)
        {
            return response.getData();
        }

        // Если не получилось, попробуем как линейный файл (READ RECORD)
        readCommand = new CommandAPDU(0x00, 0xB2, 0x01, 0x04, 256);
        response = channel.transmit(readCommand);

        if (response.getSW() == 0x9000)
        {
            return response.getData();
        }

        throw new Exception(String.format("Не удалось прочитать содержимое файла (SW=%04X)", response.getSW()));
    }

    private String formatFileData(byte[] data)
    {
        if (data == null || data.length == 0)
        {
            return "Файл пустой";
        }

        StringBuilder hexBuilder = new StringBuilder();
        StringBuilder asciiBuilder = new StringBuilder();

        // Форматируем данные как hex и ASCII
        for (int i = 0; i < data.length; i++)
        {
            if (i % 16 == 0)
            {
                if (i > 0)
                {
                    hexBuilder.append("  ").append(asciiBuilder).append("\n");
                    asciiBuilder = new StringBuilder();
                }
                hexBuilder.append(String.format("%04X: ", i));
            }

            byte b = data[i];
            hexBuilder.append(String.format("%02X ", b));

            // Преобразуем в ASCII (печатаемые символы)
            if (b >= 32 && b <= 126)
            {
                asciiBuilder.append((char) b);
            }
            else
            {
                asciiBuilder.append('.');
            }
        }

        // Добавляем остаток ASCII
        int padding = 16 - (data.length % 16);
        if (padding < 16)
        {
            for (int i = 0; i < padding * 3; i++)
            {
                hexBuilder.append(' ');
            }
        }
        hexBuilder.append("  ").append(asciiBuilder);

        return "Содержимое файла EFsume:\n\n" +
                "Длина данных: " + data.length + " байт\n\n" +
                "HEX-дамп:\n" + hexBuilder.toString();
    }

    public static void main(String[] args)
    {
        SwingUtilities.invokeLater(() ->
        {
            USIMCardReader reader = new USIMCardReader();
            reader.setVisible(true);
        });
    }
}